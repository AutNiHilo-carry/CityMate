param(
  [switch]$KeepEnvironment,
  [switch]$ParallelRelay,
  [switch]$ParallelRelayAckGap,
  [switch]$BrokerOutage,
  [switch]$ExhaustBrokerRetries,
  [switch]$OutboxAlert,
  [switch]$RedisOutage,
  [switch]$MysqlOutage,
  [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedJarSha256
)
$ErrorActionPreference = 'Stop'
$faultModes = @($ParallelRelay, $ParallelRelayAckGap, $BrokerOutage, $RedisOutage, $MysqlOutage) | Where-Object { $_ }
if (@($faultModes).Count -gt 1) { throw 'Choose one fault window.' }
if ($OutboxAlert -and -not $BrokerOutage) { throw 'OutboxAlert requires BrokerOutage.' }
if ($ExhaustBrokerRetries -and (-not $BrokerOutage -or $OutboxAlert)) {
  throw 'ExhaustBrokerRetries requires BrokerOutage without OutboxAlert.'
}
$projectDir = Split-Path $PSScriptRoot -Parent
$runId = [Guid]::NewGuid().ToString('N')
$exchange = Join-Path $projectDir ('target/crash-profile/' + $runId)
$composeArgs = @('compose', '-p', 'citymate-crash-p6', '-f', (Join-Path $projectDir 'dev/docker-compose.test.yml'))
$app = 'citymate-crash-p6-app'
$imageTag = 'citymate-crash-profile:' + $runId
$started = $false
$imageBuilt = $false
$appStarted = $false
Push-Location $projectDir
try {
  & docker info --format '{{.ServerVersion}}'
  if ($LASTEXITCODE -ne 0) { throw 'Docker engine unavailable.' }
  $existing = @(& docker ps -aq --filter 'label=com.docker.compose.project=citymate-crash-p6')
  if ($LASTEXITCODE -ne 0 -or $existing.Count -gt 0) { throw 'Inspect existing dedicated JAR profile environment first.' }
  $ports = @(18088)
  if ($OutboxAlert) { $ports += @(18089,18090) }
  foreach ($portNumber in $ports) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$portNumber)
    try { $listener.Start() } finally { $listener.Stop() }
  }
  New-Item -ItemType Directory -Path $exchange -Force | Out-Null
  $started = $true
  if ($ExpectedJarSha256) {
    $jar = Join-Path $projectDir 'target/citymate-0.0.1-SNAPSHOT.jar'
    if ((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash -ne $ExpectedJarSha256) {
      throw 'Existing JAR does not match the requested SHA-256.'
    }
  } else {
    $buildLog = Join-Path $exchange 'build.log'
    $previous = $ErrorActionPreference
    try {
      $ErrorActionPreference = 'Continue'
      & docker @composeArgs run --rm --no-deps test mvn -B '-DskipTests' package *> $buildLog
      $buildExit = $LASTEXITCODE
    } finally { $ErrorActionPreference = $previous }
    Get-Content -LiteralPath $buildLog -Tail 12
    if ($buildExit -ne 0) { throw 'Executable JAR build failed.' }
  }
  & python (Join-Path $PSScriptRoot 'prepare-packaged-profile.py') $exchange $runId
  if ($LASTEXITCODE -ne 0) { throw 'Artifact verification failed.' }
  & docker build -t $imageTag (Join-Path $exchange 'image')
  if ($LASTEXITCODE -ne 0) { throw 'Runtime image build failed.' }
  $imageBuilt = $true
  $relayCommand = ''
  if ($ParallelRelay -or $ParallelRelayAckGap -or $BrokerOutage -or $RedisOutage -or $MysqlOutage) {
    $relayCommand = "    command: ['--hmdp.mq.relay-workers=2', '--hmdp.mq.relay-batch-size=40', '--hmdp.mq.relay-delay-ms=200', '--hmdp.mq.lease-seconds=30']`n"
  }
  $consumerEnabled = 'true'
  if ($ParallelRelayAckGap) { $consumerEnabled = 'false' }
  $override = @"
services:
  app:
    image: $imageTag
    container_name: $app
${relayCommand}    ports: ['127.0.0.1:18088:8081']
    environment:
      SPRING_DATASOURCE_URL: 'jdbc:mysql://mysql:3306/hmdp_optimization_test?useSSL=false&serverTimezone=UTC&characterEncoding=utf8'
      SPRING_DATASOURCE_USERNAME: root
      SPRING_DATASOURCE_PASSWORD: isolation_test_only
      SPRING_REDIS_HOST: redis
      SPRING_REDIS_PORT: '6379'
      SPRING_REDIS_PASSWORD: ''
      HMDP_MEMCACHE_ENABLED: 'true'
      HMDP_MEMCACHE_HOST: memcached
      HMDP_MEMCACHE_TIMEOUT_MS: '1000'
      HMDP_MQ_ENABLED: 'true'
      HMDP_MQ_SECKILL_ENABLED: 'true'
      HMDP_MQ_CONSUMER_ENABLED: '$consumerEnabled'
      HMDP_MQ_NAMESERVER: 'mq-nameserver:9876'
      HMDP_MQ_GROUP_PREFIX: citymate-crash-p6
      HMDP_CDC_ENABLED: 'false'
      HMDP_ANALYTICS_ENABLED: 'false'
      CITYMATE_AI_ENABLED: 'false'
      CITYMATE_RELIABILITY_SCHEDULING_ENABLED: 'true'
      CITYMATE_CATALOG_ADMIN_IDS: '1010'
      HMDP_MONITOR_TOKEN: p6-profile-local-only
      LOGGING_LEVEL_COM_HMDP: info
"@
  if ($OutboxAlert) {
    $override += "`n" + @'
    networks:
      default:
        aliases: [java]
  prometheus:
    image: quay.io/prometheus/prometheus:v2.55.1
    entrypoint: [/bin/sh, /etc/prometheus/start.sh]
    environment:
      HMDP_MONITOR_TOKEN: p6-profile-local-only
    ports: ['127.0.0.1:18089:9090']
    volumes:
      - ./monitoring:/etc/prometheus:ro
  alertmanager:
    image: quay.io/prometheus/alertmanager:v0.27.0
    command: [--config.file=/etc/alertmanager/alertmanager.yml, --storage.path=/alertmanager]
    ports: ['127.0.0.1:18090:9093']
    volumes:
      - ./monitoring/alertmanager.yml:/etc/alertmanager/alertmanager.yml:ro
'@
  }
  $overridePath = Join-Path $exchange 'compose.runtime.yml'
  [IO.File]::WriteAllText($overridePath,$override,(New-Object Text.UTF8Encoding($false)))
  $composeArgs += @('-f',$overridePath)
  $started = $true
  & docker @composeArgs up -d --wait mysql redis memcached rocketmq
  if ($LASTEXITCODE -ne 0) { throw 'JAR runtime dependencies failed.' }
  & docker @composeArgs run --rm --no-deps mq-init
  if ($LASTEXITCODE -ne 0) { throw 'Topic initialization failed.' }
  & docker @composeArgs up -d --no-deps app
  if ($LASTEXITCODE -ne 0) { throw 'JAR runtime start failed.' }
  $appStarted = $true
  $deadline = [DateTime]::UtcNow.AddMinutes(4)
  $healthy = $false
  while ([DateTime]::UtcNow -lt $deadline) {
    try {
      $health = Invoke-RestMethod -Uri 'http://127.0.0.1:18088/actuator/health' -TimeoutSec 3
      if ($health.status -eq 'UP') { $healthy = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
  }
  if (-not $healthy) { throw 'Packaged application did not become healthy.' }
  if ($OutboxAlert) {
    & docker @composeArgs up -d --no-deps prometheus alertmanager
    if ($LASTEXITCODE -ne 0) { throw 'Isolated monitoring services did not start.' }
  }
  $raw = & docker inspect $app
  if ($LASTEXITCODE -ne 0) { throw 'Cannot verify runtime container.' }
  $runtime = @($raw | ConvertFrom-Json)[0]
  if ($runtime.Path -ne 'java' -or $runtime.Args -notcontains '-jar') { throw 'Runtime is not a standalone java -jar process.' }
  $bindMounts = @($runtime.Mounts | Where-Object { $_.Type -eq 'bind' })
  if ($bindMounts.Count -ne 0) { throw 'Runtime unexpectedly mounts host files.' }
  $jvmText = & docker exec $app sh -c 'java -version 2>&1'
  if ($LASTEXITCODE -ne 0) { throw 'Cannot read runtime JVM version.' }
  $runtimeMeta = @{ runId=$runId; imageId=$runtime.Image; runtimePath=$runtime.Path; runtimeArgs=$runtime.Args; bindMountCount=0; javaVersion=($jvmText | Out-String).Trim(); appHasTestJvm=$false; appHasMavenParent=$false }
  [IO.File]::WriteAllText((Join-Path $exchange 'runtime.json'),($runtimeMeta | ConvertTo-Json -Depth 6),(New-Object Text.UTF8Encoding($false)))
  $driver = 'verify-process-recovery.py'
  $expectedMode = 'packaged-jar-process-recovery'
  $expectedCases = 2
  $evidenceFiles = @('980701-evidence.json','980702-evidence.json')
  if ($ParallelRelay) {
    $driver = 'verify-parallel-relay-crash.py'
    $expectedMode = 'packaged-jar-parallel-relay-recovery'
    $expectedCases = 1
    $evidenceFiles = @()
  }
  if ($ParallelRelayAckGap) {
    $driver = 'verify-parallel-relay-ack-gap.py'
    $expectedMode = 'packaged-jar-parallel-relay-ack-gap'
    $expectedCases = 1
    $evidenceFiles = @()
  }
  if ($BrokerOutage) {
    $driver = 'verify-broker-outage.py'
    $expectedMode = 'packaged-jar-broker-outage'
    $expectedCases = 1
    $evidenceFiles = @()
  }
  if ($RedisOutage) {
    $driver = 'verify-redis-outage.py'
    $expectedMode = 'packaged-jar-redis-outage'
    $expectedCases = 1
    $evidenceFiles = @()
  }
  if ($MysqlOutage) {
    $driver = 'verify-mysql-outage.py'
    $expectedMode = 'packaged-jar-mysql-outage'
    $expectedCases = 1
    $evidenceFiles = @()
  }
  $driverArgs = @('--work-dir',$exchange,'--run-id',$runId,'--port','18088')
  if ($OutboxAlert) { $driverArgs += '--verify-alerts' }
  if ($ExhaustBrokerRetries) { $driverArgs += '--exhaust-retries' }
  & python (Join-Path $PSScriptRoot $driver) @driverArgs
  if ($LASTEXITCODE -ne 0) { throw 'Packaged application reconciliation failed.' }
  $report = Get-Content -LiteralPath (Join-Path $exchange 'application.json') -Raw | ConvertFrom-Json
  if (-not $report.passed -or $report.runId -ne $runId -or $report.cases.Count -ne $expectedCases -or $report.executionMode -ne $expectedMode) { throw 'Missing or stale packaged profile report.' }
  $archive = Join-Path $projectDir ('target/verification/process-recoveries/' + $runId)
  New-Item -ItemType Directory -Path $archive | Out-Null
  foreach ($file in (@('application.json','artifact.json','runtime.json') + $evidenceFiles)) {
    Copy-Item -LiteralPath (Join-Path $exchange $file) -Destination (Join-Path $archive $file)
  }
  $last = @{runId=$runId;archive=$archive}
  [IO.File]::WriteAllText((Join-Path $projectDir 'target/crash-profile/last-run.json'),($last | ConvertTo-Json),(New-Object Text.UTF8Encoding($false)))
  Write-Output "Real process recovery and reconciliation passed: $runId"
} finally {
  if ($appStarted) {
    $previous = $ErrorActionPreference
    try {
      $ErrorActionPreference = 'Continue'
      & docker logs $app *> (Join-Path $exchange 'application.log')
      Get-Content -LiteralPath (Join-Path $exchange 'application.log') -Tail 8
    } finally { $ErrorActionPreference = $previous }
  }
  if ($started -and -not $KeepEnvironment) {
    & docker @composeArgs down -v
    if ($LASTEXITCODE -ne 0) { Write-Warning 'Dedicated JAR profile cleanup failed.' }
  }
  if ($imageBuilt -and -not $KeepEnvironment) {
    $meta = & docker image inspect $imageTag
    if ($LASTEXITCODE -eq 0 -and (@($meta | ConvertFrom-Json)[0].Config.Labels.'citymate.profile.run-id' -eq $runId)) {
      & docker image rm $imageTag
    }
  }
  Pop-Location
}
