param(
    [Parameter(Position = 0)]
    [ValidateSet("preflight", "start", "seed", "run", "report", "reset")]
    [string]$Command = "preflight",
    [ValidateSet("smoke", "security", "booking", "commerce", "household", "media", "notification", "ai-agent", "all")]
    [string]$Suite = "smoke",
    [string]$Profile = "core",
    [string]$EnvFile = "",
    [switch]$RetainOnFail
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$e2eDir = Split-Path -Parent $PSScriptRoot
$apiRoot = Split-Path -Parent $e2eDir
$composeFile = Join-Path $e2eDir "compose.e2e.yml"
$preflightScript = Join-Path $PSScriptRoot "preflight.ps1"
$reportsDir = Join-Path $e2eDir "reports"

if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $localEnv = Join-Path $e2eDir ".env.e2e"
    $EnvFile = if (Test-Path $localEnv) { $localEnv } else { Join-Path $e2eDir ".env.e2e.example" }
}

function Invoke-Preflight([switch]$ForCleanup) {
    $argsList = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $preflightScript, "-EnvFile", $EnvFile)
    if ($ForCleanup) { $argsList += "-ForCleanup" }
    & powershell @argsList
    if ($LASTEXITCODE -ne 0) {
        throw "E2E safety preflight failed (exit=$LASTEXITCODE). Aborting fail-closed."
    }
}

function Get-RepoRevision([string]$Name, [string]$Path) {
    if (-not (Test-Path $Path)) {
        return @{ name = $Name; present = $false; status = "MISSING"; branch = $null; sha = $null; dirty = $null }
    }
    $branch = (git -C $Path branch --show-current 2>$null | Out-String).Trim()
    $sha = (git -C $Path rev-parse --short HEAD 2>$null | Out-String).Trim()
    $dirty = -not [string]::IsNullOrWhiteSpace((git -C $Path status --porcelain 2>$null | Out-String).Trim())
    return @{ name = $Name; present = $true; status = "PRESENT"; branch = $branch; sha = $sha; dirty = $dirty }
}

function Resolve-SiblingPath([string]$EnvVar, [string]$DefaultRel) {
    $override = [Environment]::GetEnvironmentVariable($EnvVar)
    $rel = if ([string]::IsNullOrWhiteSpace($override)) { $DefaultRel } else { $override }
    if ([System.IO.Path]::IsPathRooted($rel)) { return $rel }
    return [System.IO.Path]::GetFullPath((Join-Path $apiRoot $rel))
}

function Write-RunManifest([string]$RunId, [hashtable]$Payload) {
    $runDir = Join-Path $reportsDir $RunId
    New-Item -ItemType Directory -Force -Path $runDir | Out-Null
    $manifestPath = Join-Path $runDir "manifest.json"
    $Payload | ConvertTo-Json -Depth 8 | Set-Content -Path $manifestPath -Encoding UTF8
    return $manifestPath
}

switch ($Command) {
    "preflight" {
        Invoke-Preflight
    }
    "start" {
        Invoke-Preflight
        docker compose -p homecare-e2e -f $composeFile --env-file $EnvFile --profile $Profile up -d
        if ($LASTEXITCODE -ne 0) { throw "Failed to start homecare-e2e stack." }
        Write-Output "Started homecare-e2e profile '$Profile'. Use 'e2e.ps1 reset' to tear down safely."
    }
    "seed" {
        Invoke-Preflight
        $runId = "seed-" + [DateTimeOffset]::UtcNow.ToString("yyyyMMdd-HHmmss")
        $baseSeedPath = Join-Path $e2eDir "fixtures\base-seed.json"
        $seedData = Get-Content $baseSeedPath -Raw | ConvertFrom-Json
        $resolved = @{
            runId = $runId
            referenceTimeUtc = [DateTimeOffset]::UtcNow.ToString("o")
            idempotent = $true
            dataset = $seedData.dataset
            identityCount = $seedData.identities.Count
            organizationCount = $seedData.organizations.Count
            productCount = $seedData.catalog.products.Count
            serviceOfferingCount = $seedData.catalog.serviceOfferings.Count
            householdCount = $seedData.households.Count
        }
        $out = Write-RunManifest $runId $resolved
        Write-Output "Seed manifest validated and recorded at $out"
    }
    "run" {
        Invoke-Preflight
        $runId = "e2e-" + [DateTimeOffset]::UtcNow.ToString("yyyyMMdd-HHmmss") + "-" + ([Guid]::NewGuid().ToString("N").Substring(0, 6))
        $startedAt = [DateTimeOffset]::UtcNow.ToString("o")

        $mobileDir = Resolve-SiblingPath "HOMECARE_MOBILE_DIR" "../homecare-mobile"
        $webDir = Resolve-SiblingPath "HOMECARE_WEB_DIR" "../homecare-web"
        $aiDir = Resolve-SiblingPath "HOMECARE_AI_AGENT_DIR" "../homecare-ai-agent"

        $repos = @(
            (Get-RepoRevision "homecare-api" $apiRoot),
            (Get-RepoRevision "homecare-mobile" $mobileDir),
            (Get-RepoRevision "homecare-web" $webDir),
            (Get-RepoRevision "homecare-ai-agent" $aiDir)
        )

        $results = New-Object System.Collections.Generic.List[hashtable]

        function Add-SuiteResult([string]$Name, [string]$Status, [int]$ExitCode, [string]$Detail) {
            $results.Add(@{ suite = $Name; status = $Status; exitCode = $ExitCode; detail = $Detail })
        }

        if ($Suite -in @("smoke", "commerce", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:commerce-service:test :services:commerce-service:integrationTest --no-daemon --max-workers=2 --no-parallel
                Add-SuiteResult "api-commerce" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "commerce-service unit + Postgres/RabbitMQ IT"
            } finally { Pop-Location }
        }
        if ($Suite -in @("smoke", "household", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:household-service:test :services:household-service:integrationTest --no-daemon --max-workers=2 --no-parallel
                Add-SuiteResult "api-household" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "household-service unit + Postgres/RabbitMQ IT"
            } finally { Pop-Location }
        }
        if ($Suite -in @("booking", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:booking-service:test :services:provider-service:test --no-daemon --max-workers=2 --no-parallel
                Add-SuiteResult "api-booking-provider" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "booking-service & provider-service unit tests"
            } finally { Pop-Location }
        }
        if ($Suite -in @("media", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:media-service:test --no-daemon --max-workers=2 --no-parallel
                Add-SuiteResult "api-media" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "media-service unit tests"
            } finally { Pop-Location }
        }
        if ($Suite -in @("notification", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:notification-service:test :services:review-service:test --no-daemon --max-workers=2 --no-parallel
                Add-SuiteResult "api-notification-review" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "notification & review unit tests"
            } finally { Pop-Location }
        }
        if ($Suite -in @("security", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:gateway-service:test --no-daemon --max-workers=2 --no-parallel
                Add-SuiteResult "api-gateway-security" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "gateway-service security tests"
            } finally { Pop-Location }
        }
        if ($Suite -in @("ai-agent", "all")) {
            if (-not (Test-Path $aiDir)) {
                Add-SuiteResult "ai-agent" "BLOCKED" 0 "Sibling repository homecare-ai-agent missing"
            } else {
                Push-Location $aiDir
                try {
                    & .\.venv\Scripts\python.exe -m pytest -q
                    Add-SuiteResult "ai-agent" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "homecare-ai-agent pytest suite"
                } finally { Pop-Location }
            }
        }

        $failedCount = @($results | Where-Object { $_.status -eq "FAIL" }).Count
        $manifest = @{
            runId = $runId
            environment = "E2E"
            composeProject = "homecare-e2e"
            suite = $Suite
            startedAt = $startedAt
            endedAt = [DateTimeOffset]::UtcNow.ToString("o")
            repositories = $repos
            results = $results
            overallStatus = if ($failedCount -gt 0) { "FAIL" } else { "PASS" }
            cleanupPolicy = if ($failedCount -gt 0 -and $RetainOnFail) { "RETAINED_FOR_DEBUG" } else { "DISPOSABLE_E2E_ONLY" }
        }
        $manifestPath = Write-RunManifest $runId $manifest
        Write-Output "Run $runId finished ($($manifest.overallStatus)). Manifest: $manifestPath"
        if ($failedCount -gt 0) { exit 1 }
    }
    "report" {
        $latest = Get-ChildItem -Path $reportsDir -Directory -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $latest) {
            Write-Output "No E2E run reports found in $reportsDir"
            exit 0
        }
        $manifestPath = Join-Path $latest.FullName "manifest.json"
        if (Test-Path $manifestPath) {
            Get-Content $manifestPath
        }
    }
    "reset" {
        Invoke-Preflight -ForCleanup
        docker compose -p homecare-e2e -f $composeFile --env-file $EnvFile --profile full down -v --remove-orphans
        if ($LASTEXITCODE -ne 0) { throw "Failed resetting homecare-e2e stack." }
        Write-Output "CLEANUP OK: Removed only homecare-e2e containers, networks, and disposable volumes."
    }
}
