param([ValidateSet('routing','voucher','followup')][string]$Suite = 'routing')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$envFile = Join-Path $root '.env'
if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
  throw 'Configure the local .env before running the opt-in model evaluation.'
}
$run = [Guid]::NewGuid().ToString('N')
$folder = (New-Item -ItemType Directory -Force -Path (
  Join-Path $root "target/agent-live-routing/$run")).FullName
$project = 'citymate-live-routing-' + $run.Substring(0, 10)
$overlay = Join-Path $folder 'compose.routing.json'
$composeOverride = @{
  services = @{
    audit = @{
      environment = @{
        CITYMATE_LIVE_ROUTING = 'true'
        CITYMATE_LIVE_ROUTING_SUITE = $Suite
        CITYMATE_AI_ENABLED = 'true'
        DEEPSEEK_API_KEY = '${DEEPSEEK_API_KEY:?Configure model key}'
        DEEPSEEK_MODEL = '${DEEPSEEK_MODEL:-deepseek-flash}'
        CITYMATE_PAYMENT_MOCK_ENABLED = 'false'
      }
      volumes = @(@{type = 'bind'; source = $folder; target = '/evidence'})
    }
  }
} | ConvertTo-Json -Depth 9
[IO.File]::WriteAllText($overlay, $composeOverride, [Text.UTF8Encoding]::new($false))
$compose = @('compose', '--env-file', $envFile, '-p', $project,
  '-f', (Join-Path $root 'dev/docker-compose.test.yml'), '-f', $overlay)
$entry = @'
set -eu
mkdir -p /tmp/citymate-routing
cp -a /workspace/pom.xml /workspace/config /workspace/src /tmp/citymate-routing/
cd /tmp/citymate-routing
LC_ALL=C find pom.xml config src -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > /evidence/sources.sha256
set +e
mvn -B -Dtest=AgentLiveRoutingEvaluation -DargLine=-Xmx512m -Dcitymate.live.routing.report=/evidence/result.json test
result=$?
if [ -f target/surefire-reports/TEST-com.citymate.knowledge.AgentLiveRoutingEvaluation.xml ]; then
  cp target/surefire-reports/TEST-com.citymate.knowledge.AgentLiveRoutingEvaluation.xml /evidence/
fi
exit $result
'@
$started = $false
Write-Output "LIVE_ROUTING_RUN=$run SUITE=$Suite"
try {
  docker info --format '{{.ServerVersion}}'
  if ($LASTEXITCODE -ne 0) { throw 'Docker is unavailable.' }
  docker volume create citymate_maven-cache
  if ($LASTEXITCODE -ne 0) { throw 'Maven cache unavailable.' }
  $started = $true
  docker @compose up -d --wait mysql redis memcached
  if ($LASTEXITCODE -ne 0) { throw 'Could not start isolated services.' }
  $previous = $ErrorActionPreference
  try {
    $ErrorActionPreference = 'Continue'
    docker @compose run --rm --no-deps audit sh -c ($entry.Replace("`r", '')) *> (
      Join-Path $folder 'maven.log')
    $testExit = $LASTEXITCODE
  } finally {
    $ErrorActionPreference = $previous
  }
  if ($testExit -ne 0) { throw "Routing evaluation failed. See $folder." }
  $report = Join-Path $folder 'result.json'
  if (-not (Test-Path -LiteralPath $report)) { throw "No model results. See $folder." }
  $graded = Get-Content -LiteralPath $report -Raw -Encoding UTF8 | ConvertFrom-Json
  foreach ($case in $graded.cases) {
    Write-Output "$($case.id) passed=$($case.passed) status=$($case.status)"
  }
  Write-Output "Live routing checks passed $($graded.passedCount)/$($graded.caseCount). Report: $report"
  if (-not $graded.allPassed) { throw "One or more live routing checks failed. See $report." }
} finally {
  if ($started) {
    docker @compose down -v
    if ($LASTEXITCODE -ne 0) { throw "Could not clean isolated project $project." }
  }
}
