param(
    [Parameter(Position = 0)]
    [ValidateSet("preflight", "start", "seed", "run", "regression", "report", "reset")]
    [string]$Command = "preflight",
    [ValidateSet("security", "household", "commerce", "booking", "ai-live", "external-supabase", "external-vnpay", "ai-agent", "media", "notification", "smoke", "all")]
    [string]$Suite = "all",
    [string]$Profile = "full",
    [string]$EnvFile = "",
    [switch]$RetainOnFail,
    [switch]$AutoCleanup
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$e2eDir = Split-Path -Parent $PSScriptRoot
$apiRoot = Split-Path -Parent $e2eDir
$composeFile = Join-Path $e2eDir "compose.e2e.yml"
$preflightScript = Join-Path $PSScriptRoot "preflight.ps1"
$seedScript = Join-Path $PSScriptRoot "e2e_seed.py"
$scenariosScript = Join-Path $PSScriptRoot "e2e_scenarios.py"
$reportsDir = Join-Path $e2eDir "reports"
$retainLockPath = Join-Path $reportsDir ".retained-failed-run.json"

if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $localEnv = Join-Path $e2eDir ".env.e2e"
    $EnvFile = if (Test-Path $localEnv) { $localEnv } else { Join-Path $e2eDir ".env.e2e.example" }
}

function Resolve-SiblingPath([string]$EnvVar, [string]$DefaultRel) {
    $override = [Environment]::GetEnvironmentVariable($EnvVar)
    $rel = if ([string]::IsNullOrWhiteSpace($override)) { $DefaultRel } else { $override }
    if ([System.IO.Path]::IsPathRooted($rel)) { return $rel }
    return [System.IO.Path]::GetFullPath((Join-Path $apiRoot $rel))
}

function Resolve-PythonExe() {
    $aiDir = Resolve-SiblingPath "HOMECARE_AI_AGENT_DIR" "../homecare-ai-agent"
    $venvPy = Join-Path $aiDir ".venv\Scripts\python.exe"
    if (Test-Path $venvPy) { return $venvPy }
    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "Python 3 executable not found for E2E seed/scenario runner."
}

function Invoke-Preflight([switch]$ForCleanup, [switch]$RequireExternalSupabase, [switch]$RequireExternalVnpay) {
    $resolvedTmp = Join-Path ([System.IO.Path]::GetTempPath()) ("homecare-e2e-resolved-" + [Guid]::NewGuid().ToString("N") + ".json")
    $argsList = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $preflightScript, "-EnvFile", $EnvFile, "-ResolvedOutPath", $resolvedTmp)
    if ($ForCleanup) { $argsList += "-ForCleanup" }
    if ($RequireExternalSupabase) { $argsList += "-RequireExternalSupabase" }
    if ($RequireExternalVnpay) { $argsList += "-RequireExternalVnpay" }
    try {
        & powershell @argsList | Out-Host
        if ($LASTEXITCODE -ne 0) {
            throw "E2E safety preflight failed (exit=$LASTEXITCODE). Aborting fail-closed."
        }
        if (Test-Path $resolvedTmp) {
            return (Get-Content $resolvedTmp -Raw | ConvertFrom-Json)
        }
        return $null
    } finally {
        if (Test-Path $resolvedTmp) { Remove-Item -Force $resolvedTmp -ErrorAction SilentlyContinue }
    }
}

function Invoke-WithResolvedEnv([object]$Resolved, [scriptblock]$Action) {
    $keys = @("E2E_GATEWAY_PORT", "E2E_JWKS_PORT", "E2E_AI_PORT", "E2E_GATEWAY_URL", "E2E_JWKS_URL", "E2E_AI_URL")
    $saved = @{}
    foreach ($k in $keys) {
        $saved[$k] = [Environment]::GetEnvironmentVariable($k)
        if ($null -ne $Resolved -and $null -ne $Resolved.$k) {
            [Environment]::SetEnvironmentVariable($k, [string]$Resolved.$k)
        }
    }
    try {
        & $Action
    } finally {
        foreach ($k in $keys) {
            [Environment]::SetEnvironmentVariable($k, $saved[$k])
        }
    }
}

function Get-RepoRevision([string]$Name, [string]$Path) {
    if (-not (Test-Path $Path)) {
        return @{ name = $Name; present = $false; status = "MISSING"; branch = $null; sha = $null; dirty = $null }
    }
    $branch = (git -C $Path branch --show-current 2>$null | Out-String).Trim()
    $sha = (git -C $Path rev-parse HEAD 2>$null | Out-String).Trim()
    $dirty = -not [string]::IsNullOrWhiteSpace((git -C $Path status --porcelain 2>$null | Out-String).Trim())
    return @{ name = $Name; present = $true; status = "PRESENT"; branch = $branch; sha = $sha; dirty = $dirty }
}

function Get-AllRepoRevisions() {
    $mobileDir = Resolve-SiblingPath "HOMECARE_MOBILE_DIR" "../homecare-mobile"
    $webDir = Resolve-SiblingPath "HOMECARE_WEB_DIR" "../homecare-web"
    $aiDir = Resolve-SiblingPath "HOMECARE_AI_AGENT_DIR" "../homecare-ai-agent"
    return @(
        (Get-RepoRevision "homecare-api" $apiRoot),
        (Get-RepoRevision "homecare-mobile" $mobileDir),
        (Get-RepoRevision "homecare-web" $webDir),
        (Get-RepoRevision "homecare-ai-agent" $aiDir)
    )
}

function Write-RunManifest([string]$RunId, [hashtable]$Payload) {
    $runDir = Join-Path $reportsDir $RunId
    New-Item -ItemType Directory -Force -Path $runDir | Out-Null
    $manifestPath = Join-Path $runDir "manifest.json"
    $Payload | ConvertTo-Json -Depth 10 | Set-Content -Path $manifestPath -Encoding UTF8
    return $manifestPath
}

function Compute-OverallStatus([System.Collections.Generic.List[hashtable]]$Results) {
    $failed = @($Results | Where-Object { $_.status -eq "FAIL" }).Count
    $blocked = @($Results | Where-Object { $_.status -eq "BLOCKED" }).Count
    $passed = @($Results | Where-Object { $_.status -eq "PASS" }).Count
    if ($failed -gt 0) { return @{ status = "FAIL"; exitCode = 1 } }
    if ($blocked -gt 0) { return @{ status = "BLOCKED"; exitCode = 2 } }
    if ($passed -eq 0) { return @{ status = "BLOCKED"; exitCode = 2 } }
    return @{ status = "PASS"; exitCode = 0 }
}

switch ($Command) {
    "preflight" {
        Invoke-Preflight
    }
    "start" {
        Invoke-Preflight
        docker compose -p homecare-e2e -f $composeFile --env-file $EnvFile --profile $Profile up -d --wait
        if ($LASTEXITCODE -ne 0) { throw "Failed to start homecare-e2e stack (profile=$Profile)." }
        Write-Output "Started homecare-e2e profile '$Profile' (all healthchecks passing)."
    }
    "seed" {
        $resolvedCfg = Invoke-Preflight
        $py = Resolve-PythonExe
        $runId = "seed-" + [DateTimeOffset]::UtcNow.ToString("yyyyMMdd-HHmmss")
        $resolvedPath = Join-Path $reportsDir "resolved-seed.json"
        $env:E2E_RESOLVED_SEED_PATH = $resolvedPath
        Invoke-WithResolvedEnv $resolvedCfg {
            & $py $seedScript
        }
        if ($LASTEXITCODE -ne 0) { throw "Real E2E seed provisioning failed (exit=$LASTEXITCODE)." }
        $seedObj = Get-Content $resolvedPath -Raw | ConvertFrom-Json
        $manifestPath = Write-RunManifest $runId @{
            runId = $runId
            command = "seed"
            environment = "E2E"
            composeProject = "homecare-e2e"
            repositories = (Get-AllRepoRevisions)
            resolvedSeedPath = $resolvedPath
            persistedCounts = $seedObj.persistedCounts
            organizations = $seedObj.organizations
            products = $seedObj.products
            devices = $seedObj.devices
            overallStatus = "PASS"
        }
        Write-Output "Seed manifest recorded at $manifestPath"
    }
    "run" {
        $resolvedCfg = Invoke-Preflight
        if (Test-Path $retainLockPath) {
            $lockInfo = Get-Content $retainLockPath -Raw
            throw "Refused: A previously failed E2E run is retained for debugging ($retainLockPath). Run 'e2e.ps1 reset' before starting a new run. Details: $lockInfo"
        }
        $py = Resolve-PythonExe
        $runId = "e2e-" + [DateTimeOffset]::UtcNow.ToString("yyyyMMdd-HHmmss") + "-" + ([Guid]::NewGuid().ToString("N").Substring(0, 6))
        $runDir = Join-Path $reportsDir $runId
        New-Item -ItemType Directory -Force -Path $runDir | Out-Null
        $startedAt = [DateTimeOffset]::UtcNow.ToString("o")
        $results = New-Object System.Collections.Generic.List[hashtable]

        function Add-RunResult([string]$Name, [string]$Status, [int]$ExitCode, [string]$Detail, [string]$CommandStr) {
            $results.Add(@{ suite = $Name; status = $Status; exitCode = $ExitCode; detail = $Detail; command = $CommandStr })
        }

        if ($Suite -in @("security", "household", "commerce", "booking", "ai-live", "all")) {
            $scenarioOut = Join-Path $runDir "scenarios.json"
            $cmdStr = "$py $scenariosScript --suite $Suite --out $scenarioOut"
            Invoke-WithResolvedEnv $resolvedCfg {
                & $py $scenariosScript --suite $Suite --out $scenarioOut
            }
            $code = $LASTEXITCODE
            if ($code -eq 2) {
                Add-RunResult "live-gateway-$Suite" "BLOCKED" $code "Resolved seed missing or stack unavailable" $cmdStr
            } elseif ($code -eq 0) {
                Add-RunResult "live-gateway-$Suite" "PASS" 0 "Live Gateway business E2E scenarios passed (evidence: $scenarioOut)" $cmdStr
            } else {
                Add-RunResult "live-gateway-$Suite" "FAIL" $code "Live Gateway business E2E scenarios failed (evidence: $scenarioOut)" $cmdStr
            }
        }
        if ($Suite -in @("media", "notification")) {
            Add-RunResult "live-gateway-$Suite" "BLOCKED" 2 "Live $Suite scenario is not yet implemented in e2e_scenarios.py (use 'e2e.ps1 regression' for unit tests; PRIVATE_EVIDENCE upload is covered inside 'commerce')." "e2e_scenarios.py"
        }
        if ($Suite -eq "external-supabase") {
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            & powershell -NoProfile -ExecutionPolicy Bypass -File $preflightScript -EnvFile $EnvFile -RequireExternalSupabase *> $null
            $pfCode = $LASTEXITCODE
            $ErrorActionPreference = $prevEap
            if ($pfCode -ne 0) {
                Add-RunResult "external-supabase" "BLOCKED" 2 "Dedicated E2E Supabase project not configured (E2E_AUTH_MODE=supabase-e2e + allowlist required)" "preflight -RequireExternalSupabase"
            } else {
                Add-RunResult "external-supabase" "BLOCKED" 2 "CONFIG_VERIFIED_ONLY: External Supabase login/refresh/storage live scenario not yet executed; refusing to report PASS on config check alone." "preflight -RequireExternalSupabase"
            }
        }
        if ($Suite -eq "external-vnpay") {
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            & powershell -NoProfile -ExecutionPolicy Bypass -File $preflightScript -EnvFile $EnvFile -RequireExternalVnpay *> $null
            $pfCode = $LASTEXITCODE
            $ErrorActionPreference = $prevEap
            if ($pfCode -ne 0) {
                Add-RunResult "external-vnpay" "BLOCKED" 2 "Real VNPay Sandbox credentials + public HTTPS callback not configured" "preflight -RequireExternalVnpay"
            } else {
                Add-RunResult "external-vnpay" "BLOCKED" 2 "CONFIG_VERIFIED_ONLY: Real VNPay Sandbox IPN/Return live scenario not yet executed; refusing to report PASS on config check alone." "preflight -RequireExternalVnpay"
            }
        }

        $agg = Compute-OverallStatus $results
        $cleanupAction = "NONE"
        if ($agg.status -eq "FAIL" -and $RetainOnFail) {
            $cleanupAction = "RETAINED_FOR_DEBUG"
            @{ runId = $runId; retainedAt = [DateTimeOffset]::UtcNow.ToString("o"); suite = $Suite } | ConvertTo-Json | Set-Content -Path $retainLockPath -Encoding UTF8
        }

        $manifest = @{
            runId = $runId
            command = "run"
            environment = "E2E"
            composeProject = "homecare-e2e"
            suite = $Suite
            startedAt = $startedAt
            endedAt = [DateTimeOffset]::UtcNow.ToString("o")
            repositories = (Get-AllRepoRevisions)
            results = $results
            overallStatus = $agg.status
            exitCode = $agg.exitCode
            cleanupAction = $cleanupAction
        }
        $manifestPath = Write-RunManifest $runId $manifest

        if ($agg.status -eq "PASS" -and $AutoCleanup) {
            Invoke-Preflight -ForCleanup | Out-Null
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            docker compose -p homecare-e2e -f $composeFile --env-file $EnvFile --profile full down -v --remove-orphans
            $downCode = $LASTEXITCODE
            $ErrorActionPreference = $prevEap
            if ($downCode -eq 0) {
                $manifest.cleanupAction = "CLEANED_AFTER_PASS"
            } else {
                $manifest.cleanupAction = "CLEANUP_FAILED"
                $manifest.overallStatus = "FAIL"
                $manifest.exitCode = 1
                $agg = @{ status = "FAIL"; exitCode = 1 }
            }
            Write-RunManifest $runId $manifest | Out-Null
        }

        Write-Output "Run $runId finished ($($agg.status), exit=$($agg.exitCode)). Manifest: $manifestPath"
        exit $agg.exitCode
    }
    "regression" {
        Invoke-Preflight
        $runId = "reg-" + [DateTimeOffset]::UtcNow.ToString("yyyyMMdd-HHmmss") + "-" + ([Guid]::NewGuid().ToString("N").Substring(0, 6))
        $startedAt = [DateTimeOffset]::UtcNow.ToString("o")
        $aiDir = Resolve-SiblingPath "HOMECARE_AI_AGENT_DIR" "../homecare-ai-agent"
        $results = New-Object System.Collections.Generic.List[hashtable]

        function Add-RegResult([string]$Name, [string]$Status, [int]$ExitCode, [string]$Detail, [string]$CommandStr) {
            $results.Add(@{ suite = $Name; status = $Status; exitCode = $ExitCode; detail = $Detail; command = $CommandStr })
        }

        if ($Suite -in @("smoke", "commerce", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:commerce-service:test :services:commerce-service:integrationTest --no-daemon --max-workers=2 --no-parallel
                Add-RegResult "regression-commerce" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "commerce-service unit + IT" "gradlew :services:commerce-service:test integrationTest"
            } finally { Pop-Location }
        }
        if ($Suite -in @("smoke", "household", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:household-service:test :services:household-service:integrationTest --no-daemon --max-workers=2 --no-parallel
                Add-RegResult "regression-household" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "household-service unit + IT" "gradlew :services:household-service:test integrationTest"
            } finally { Pop-Location }
        }
        if ($Suite -in @("booking", "all")) {
            Push-Location $apiRoot
            try {
                & .\gradlew.bat :services:booking-service:test :services:provider-service:test --no-daemon --max-workers=2 --no-parallel
                Add-RegResult "regression-booking-provider" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "booking & provider unit tests" "gradlew :services:booking-service:test :services:provider-service:test"
            } finally { Pop-Location }
        }
        if ($Suite -in @("ai-agent", "all")) {
            if (-not (Test-Path $aiDir)) {
                Add-RegResult "regression-ai-agent" "BLOCKED" 2 "Sibling repository homecare-ai-agent missing" "pytest -q"
            } else {
                Push-Location $aiDir
                try {
                    & .\.venv\Scripts\python.exe -m pytest -q
                    Add-RegResult "regression-ai-agent" $(if ($LASTEXITCODE -eq 0) { "PASS" } else { "FAIL" }) $LASTEXITCODE "homecare-ai-agent pytest suite" "python -m pytest -q"
                } finally { Pop-Location }
            }
        }

        $agg = Compute-OverallStatus $results
        $manifest = @{
            runId = $runId
            command = "regression"
            environment = "E2E"
            suite = $Suite
            startedAt = $startedAt
            endedAt = [DateTimeOffset]::UtcNow.ToString("o")
            repositories = (Get-AllRepoRevisions)
            results = $results
            overallStatus = $agg.status
            exitCode = $agg.exitCode
        }
        $manifestPath = Write-RunManifest $runId $manifest
        Write-Output "Regression $runId finished ($($agg.status), exit=$($agg.exitCode)). Manifest: $manifestPath"
        exit $agg.exitCode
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
        if (Test-Path $retainLockPath) {
            Remove-Item -Force $retainLockPath
        }
        docker compose -p homecare-e2e -f $composeFile --env-file $EnvFile --profile full down -v --remove-orphans
        if ($LASTEXITCODE -ne 0) { throw "Failed resetting homecare-e2e stack." }
        Write-Output "CLEANUP OK: Removed only homecare-e2e containers, networks, and disposable volumes."
    }
}
