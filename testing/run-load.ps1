param(
    [Alias('Profile')] [ValidateSet('default','evaluation','smoke','edge','batch','surge')] [string] $WorkloadProfile = 'default',
    [ValidatePattern('^[A-Za-z0-9_-]{1,64}$')] [string] $RunName,
    [int] $Port = 18762,
    [Nullable[int]] $Orders,
    [Nullable[int]] $Riders,
    [Nullable[double]] $Duration,
    [Nullable[int]] $Capacity,
    [Nullable[double]] $Drain,
    [int] $Concurrency = 24,
    [int] $Seed = 42,
    [switch] $Batching,
    [switch] $Surge,
    [switch] $RateLimit,
    [switch] $RateLimitProbe,
    [switch] $K6
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$suffix = [guid]::NewGuid().ToString('N').Substring(0,8)
$project = "tomato-load-$suffix"
if (!$RunName) { $RunName = "$WorkloadProfile-$suffix" }

# Run this file in a child PowerShell process so temporary credentials do not affect the caller.
$env:DB_NAME = 'tomato'
$env:DB_USER = 'tomato_app'
$env:DB_URL = 'jdbc:postgresql://db:5432/tomato'
$env:DB_POOL_SIZE = '10'
$env:SPRING_PROFILES_ACTIVE = 'local'
$env:EVALUATION_MODE = 'true'
$env:BATCHING_ENABLED = if ($Batching -or $WorkloadProfile -eq 'batch') { 'true' } else { 'false' }
$env:BATCHING_PICKUP_METERS = '100'
$env:BATCHING_DESTINATION_METERS = '1000'
$env:BATCHING_DETOUR_METERS = '1500'
$env:SURGE_ENABLED = if ($Surge -or $WorkloadProfile -eq 'surge') { 'true' } else { 'false' }
$env:SURGE_PRESSURE_THRESHOLD = '2.0'
$env:SURGE_MIN_WAITING_ORDERS = '3'
$env:SURGE_MAX_RADIUS_METERS = '8000'
$env:RATE_LIMIT_ENABLED = if ($RateLimit -or $RateLimitProbe) { 'true' } else { 'false' }
$env:RATE_LIMIT_LOCATION = if ($RateLimitProbe) { '2,60' } else { '20,120' }
$env:SIM_RATE_LIMIT_PROBE = if ($RateLimitProbe) { 'true' } else { 'false' }
$env:DISPATCH_ENABLED = 'true'
$env:DISPATCH_WORKERS = '2'
$env:DISPATCH_POLL_MS = '250'
$env:DISPATCH_LEASE_SECONDS = '30'
$env:OFFER_TIMEOUT_SECONDS = '30'
$env:OFFER_EXPIRY_POLL_MS = '250'
$env:OFFER_EXPIRY_BATCH_SIZE = '32'
$env:RIDER_OFFLINE_TIMEOUT_SECONDS = '60'
$env:DISPATCH_RADIUS_METERS = '5000'
$env:JWT_EXPIRATION_SECONDS = '3600'
$env:TRACKING_REFRESH_MS = '1000'
$env:TRACKING_HEARTBEAT_MS = '10000'
$env:TRACKING_STREAM_TIMEOUT_SECONDS = '900'
$env:TRACKING_MAX_SUBSCRIBERS = '512'
$env:ETA_RIDER_SPEED_KMH = '25'
$env:ETA_ROAD_FACTOR = '1.3'
$env:LOG_LEVEL = 'WARN'
$env:CLOUDFLARE_ACCOUNT_ID = ''
$env:CLOUDFLARE_API_TOKEN = ''
$env:APP_PORT = "$Port"
foreach ($name in 'DB_PASSWORD','DB_ADMIN_PASSWORD','JWT_SIGNING_KEY','PAYMENT_WEBHOOK_SECRET','METRICS_TOKEN','GRAFANA_ADMIN_PASSWORD') {
    Set-Item "Env:$name" ([Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)))
}
$env:SIM_PROFILE = $WorkloadProfile
$env:SIM_RUN_NAME = $RunName
$env:SIM_BASE_URL = 'http://app:8080'
$env:SIM_CONCURRENCY = "$Concurrency"
$env:SIM_SEED = "$Seed"
$env:SIM_ORDERS = "$Orders"
$env:SIM_RIDERS = "$Riders"
$env:SIM_DURATION = "$Duration"
$env:SIM_RIDER_CAPACITY = "$Capacity"
$env:SIM_DRAIN_SECONDS = "$Drain"
$flags = @('-p',$project,'-f','compose.yaml','-f','testing/compose.load.yaml')

Push-Location (Join-Path $PSScriptRoot '..')
try {
    New-Item -ItemType Directory -Path "target/simulator/$RunName" -Force | Out-Null
    docker compose @flags --profile '*' config -q
    docker compose @flags up -d --build --wait --wait-timeout 120 app db
    $PSNativeCommandUseErrorActionPreference = $false
    docker compose @flags run --rm --no-deps simulator
    $simulatorExit = $LASTEXITCODE
    docker compose @flags run --rm --no-deps verifier
    $verifierExit = $LASTEXITCODE
    $k6Exit = 0
    if ($K6) {
        docker compose @flags run --rm --no-deps k6 run --vus 2 --iterations 20 /scripts/health.js
        $k6Exit = $LASTEXITCODE
    }
    Write-Output "simulator_exit=$simulatorExit verifier_exit=$verifierExit k6_exit=$k6Exit"
    if ($simulatorExit -or $verifierExit -or $k6Exit) {
        throw 'One or more workload checks failed'
    }
} finally {
    $PSNativeCommandUseErrorActionPreference = $false
    docker compose @flags logs --no-color app *> "target/simulator/$RunName/app.log"
    docker compose @flags down
    Pop-Location
}
