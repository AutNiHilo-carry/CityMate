param([ValidateSet('reproduce','regression','broker','redis-reproduce','reliability','cache-ablation')][string]$Mode='regression')
$ErrorActionPreference='Stop'
$projectDir=Split-Path $PSScriptRoot -Parent
$runId=[Guid]::NewGuid().ToString('N')
$exchange=Join-Path $projectDir ('target/logic-audit/'+$runId)
$project='citymate-logic-audit-'+$runId.Substring(0,12)
$envFile=Join-Path $exchange 'empty.env'
$compose=@('compose','--env-file',$envFile,'-p',$project,'-f',(Join-Path $projectDir 'dev/docker-compose.test.yml'))
$started=$false
$gitHead=$null
$stage='docker'
Push-Location $projectDir
try {
  New-Item -ItemType Directory -Force -Path $exchange | Out-Null
  & docker info --format '{{.ServerVersion}}'
  if ($LASTEXITCODE -ne 0) {throw 'Docker unavailable.'}
  $stage='prepare'
  $gitHead=(& git rev-parse HEAD)
  if ($LASTEXITCODE -ne 0) {throw 'Cannot identify the current Git commit.'}
  $gitStatus=@(& git status --porcelain)
  if ($LASTEXITCODE -ne 0) {throw 'Cannot identify uncommitted changes.'}
  & docker volume create citymate_maven-cache
  if ($LASTEXITCODE -ne 0) {throw 'Cannot create the Maven cache volume.'}
  [IO.File]::WriteAllText($envFile,'')
  $override=@{services=@{audit=@{volumes=@(@{
    type='bind'; source=$exchange; target='/evidence'
  })}}} | ConvertTo-Json -Depth 8
  $overridePath=Join-Path $exchange 'compose.audit.json'
  [IO.File]::WriteAllText($overridePath,$override,(New-Object Text.UTF8Encoding($false)))
  $compose+=@('-f',$overridePath)
  if ($Mode -eq 'reproduce') {$tests='AccessGuardRoutingTest,OrderExpiryBatchTest,VoucherOrderReliabilityTest#nonexistentOrdinaryVoucherDoesNotCommitItsSerializationSlot,MetricsPathSecurityTest'}
  elseif ($Mode -eq 'redis-reproduce') {$tests='SeckillCompensationIntegrationTest#invalidNumericStockDoesNotDestroyTheOwnerNeededForRetry'}
  elseif ($Mode -eq 'cache-ablation') {$tests='CacheBenchmarkIntegrationTest#compareMemcacheWithTheSameRedisAndLocalCache'}
  elseif ($Mode -eq 'broker') {$tests='RocketMqIntegrationTest,KafkaBehaviorIntegrationTest,CacheCdcIntegrationTest,CanalPauseRecoveryIntegrationTest,ExperienceIntegrationTest'}
  elseif ($Mode -eq 'reliability') {$tests='MessagingIntegrationTest,OutboxRelayMetricsTest,CacheCdcIntegrationTest,CanalPauseRecoveryIntegrationTest,CanalBatchTest,CacheChangeProjectorTest'}
  else {$tests='*Test,!RedissonTest,!CacheBenchmarkIntegrationTest,!CacheCdcIntegrationTest,!CanalPauseRecoveryIntegrationTest,!KafkaBehaviorIntegrationTest,!RocketMqIntegrationTest,!ExperienceIntegrationTest,!IndependentTransactionProfileIntegrationTest,!TransactionBaselineIntegrationTest'}
  if ($Mode -ne 'reproduce') {
    $stage='dependency-startup'
    $started=$true
    if ($Mode -eq 'broker') {
      & docker @compose up -d --wait mysql redis memcached rocketmq kafka canal
      if ($LASTEXITCODE -ne 0) {throw 'Broker dependencies failed.'}
      $stage='rocketmq-topics'
      & docker @compose run --rm --no-deps mq-init
      if ($LASTEXITCODE -ne 0) {throw 'MQ topics failed.'}
      $stage='kafka-topic'
      & docker @compose run --rm --no-deps kafka-init
    } elseif ($Mode -eq 'reliability') {& docker @compose up -d --wait mysql redis memcached canal}
    else {& docker @compose up -d --wait mysql redis memcached}
    if ($LASTEXITCODE -ne 0) {throw 'Isolated dependencies failed.'}
  }
  $stage='run-tests'
  $logPath=Join-Path $exchange 'maven.log'
  $testStarted=[DateTime]::UtcNow
  $prior=$ErrorActionPreference
  try {
    $ErrorActionPreference='Continue'
    $auditCommand = @'
set -eu
mkdir -p /tmp/citymate-audit
cp -a /workspace/pom.xml /workspace/config /workspace/src /tmp/citymate-audit/
cd /tmp/citymate-audit
LC_ALL=C find pom.xml config src -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > /evidence/sources.sha256
set +e
mvn -B -Dtest=__TESTS__ -DargLine=-Xmx512m -Dspring.test.context.cache.maxSize=1 -Dcitymate.script-loading-test=true -Dcitymate.cache.ablation=__ABLATION__ -Dcitymate.evidence.dir=/evidence/integration-evidence test
result=$?
set -e
mkdir -p /evidence/reports
if [ -d target/surefire-reports ]; then
  cp -a target/surefire-reports/. /evidence/reports/
elif [ "$result" -eq 0 ]; then
  exit 1
fi
exit $result
'@
    $auditCommand=$auditCommand.Replace('__TESTS__',$tests).Replace('__ABLATION__',([string]($Mode -eq 'cache-ablation')).ToLowerInvariant()).Replace("`r",'')
    & docker @compose run --rm --no-deps audit sh -c $auditCommand *> $logPath
    $testExit=$LASTEXITCODE
  } finally {$ErrorActionPreference=$prior}
  New-Item -ItemType Directory -Force -Path (Join-Path $exchange 'reports') | Out-Null
  Get-Content -LiteralPath $logPath -Tail 20
  $fingerprintPath=Join-Path $exchange 'sources.sha256'
  $fingerprint=if (Test-Path -LiteralPath $fingerprintPath) {
    (Get-FileHash -Algorithm SHA256 -LiteralPath $fingerprintPath).Hash.ToLowerInvariant()
  }
  $result=@{runId=$runId;mode=$Mode;exitCode=$testExit;tests=$tests;gitHead=$gitHead;gitDirty=($gitStatus.Count -gt 0);sourceManifestSha256=$fingerprint;containerSourceReadOnly=$true}
  [IO.File]::WriteAllText((Join-Path $exchange 'result.json'),($result | ConvertTo-Json),(New-Object Text.UTF8Encoding($false)))
  Write-Output "AUDIT_RUN=$runId MODE=$Mode EXIT=$testExit"
  if ($testExit -ne 0) {throw 'Audit tests have failures; see fresh run reports.'}
} catch {
  if ((Test-Path -LiteralPath $exchange) -and
      !(Test-Path -LiteralPath (Join-Path $exchange 'result.json'))) {
    $failure=@{runId=$runId;mode=$Mode;gitHead=$gitHead;stage=$stage;status='FAILED';error=$_.Exception.Message}
    [IO.File]::WriteAllText((Join-Path $exchange 'setup-failure.json'),($failure | ConvertTo-Json),(New-Object Text.UTF8Encoding($false)))
  }
  throw
} finally {
  if ($started) {& docker @compose down -v}
  Pop-Location
}
