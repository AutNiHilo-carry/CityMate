param([switch]$KeepEnvironment)

$ErrorActionPreference = 'Stop'
$projectDir = Split-Path $PSScriptRoot -Parent
$composeFile = Join-Path $projectDir 'dev/docker-compose.test.yml'
$composeArgs = @('compose', '-p', 'citymate-transaction-p6', '-f', $composeFile)
$testClasses = 'TransactionBaselineIntegrationTest'
$runId = [Guid]::NewGuid().ToString('N')
$evidenceDir = 'target/verification/transaction-baselines/' + $runId
$runDir = Join-Path $projectDir $evidenceDir
$logPath = Join-Path $runDir 'maven.log'
$started = $false
$runStarted = [DateTimeOffset]::UtcNow
$rawReport = Join-Path $runDir 'phase6-transaction-baseline.json'

Push-Location $projectDir
try {
  & docker info --format '{{.ServerVersion}}'
  if ($LASTEXITCODE -ne 0) { throw 'Docker engine is unavailable. Restore it before running integration tests.' }
  New-Item -ItemType Directory -Force -Path $runDir | Out-Null
  $started = $true
  & docker @composeArgs up -d --wait mysql redis memcached rocketmq
  if ($LASTEXITCODE -ne 0) { throw 'Isolated dependencies failed to start.' }
  & docker @composeArgs run --rm --no-deps mq-init
  if ($LASTEXITCODE -ne 0) { throw 'RocketMQ topic initialization failed.' }
  # Windows PowerShell treats redirected native stderr as error records.
  # Docker writes normal progress there; judge the result by its exit code.
  $previousErrorAction = $ErrorActionPreference
  try {
    $ErrorActionPreference = 'Continue'
    & docker @composeArgs run --rm --no-deps test mvn -B `
      "-Dtest=$testClasses" '-DargLine=-Xmx512m' '-Dcitymate.baseline=true' '-Dspring.test.context.cache.maxSize=1' `
      "-Dcitymate.evidence.dir=/workspace/$evidenceDir" "-Dcitymate.test.reports=/workspace/$evidenceDir/junit" `
      test *> $logPath
    $testExit = $LASTEXITCODE
  } finally {
    $ErrorActionPreference = $previousErrorAction
  }
  Get-Content -LiteralPath $logPath -Tail 30
  if ($testExit -ne 0) { throw "Transaction baseline failed. See $logPath." }
  [xml]$junit = Get-Content -LiteralPath (Join-Path $runDir 'junit/TEST-com.citymate.reliability.TransactionBaselineIntegrationTest.xml') -Raw
  $suite = $junit.testsuite
  if ([int]$suite.tests -ne 1 -or [int]$suite.failures -ne 0 -or [int]$suite.errors -ne 0 -or [int]$suite.skipped -ne 0) {
    throw 'Baseline test did not execute successfully.'
  }
  $report = Get-Content -LiteralPath $rawReport -Raw | ConvertFrom-Json
  if (-not $report.passed -or $report.rounds.Count -ne 3 -or [DateTimeOffset]::Parse($report.generatedAt) -lt $runStarted) {
    throw 'Missing, failed or stale baseline report.'
  }
  Write-Output 'Finite HTTP baseline and three reconciliation rounds passed. This is not a maximum capacity measurement.'
  Write-Output $rawReport
} finally {
  if ($started -and -not $KeepEnvironment) {
    # Only this dedicated test project; external Maven cache and business volumes remain intact.
    & docker @composeArgs down -v
    if ($LASTEXITCODE -ne 0) { Write-Warning 'Test environment cleanup did not complete.' }
  }
  Pop-Location
}
