#Requires -Version 5.1
<#
.SYNOPSIS
    Validates local deploy/azure/.env and uploads it to GitHub Environment Secret AZURE_ENV_FILE
    for Tanh1603/homecare-api (environment: azure-dev) via GitHub CLI stdin.
    Never prints secret values and never passes secrets via command-line arguments.
#>

[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [string]$EnvFile = "",
    [string]$GitHubOwner = "Tanh1603",
    [string]$GitHubRepo = "homecare-api",
    [string]$GitHubEnvironment = "azure-dev",
    [string]$SecretName = "AZURE_ENV_FILE"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $EnvFile = Join-Path $PSScriptRoot ".env"
}

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RequiredKeys = @(
    "HOMECARE_DOMAIN",
    "GHCR_OWNER",
    "EUREKA_USERNAME",
    "EUREKA_PASSWORD",
    "INTERNAL_GATEWAY_SECRET",
    "INTERNAL_WORKLOAD_TOKEN",
    "CORS_ALLOWED_ORIGINS",
    "REDIS_URL",
    "RABBITMQ_URL",
    "HOUSEHOLD_DB_URL",
    "HOUSEHOLD_DB_USER",
    "HOUSEHOLD_DB_PASSWORD",
    "PROVIDER_DB_URL",
    "PROVIDER_DB_USER",
    "PROVIDER_DB_PASSWORD",
    "BOOKING_DB_URL",
    "BOOKING_DB_USER",
    "BOOKING_DB_PASSWORD",
    "COMMERCE_DB_URL",
    "COMMERCE_DB_USER",
    "COMMERCE_DB_PASSWORD",
    "REVIEW_DB_URL",
    "REVIEW_DB_USER",
    "REVIEW_DB_PASSWORD",
    "NOTIFICATION_DB_URL",
    "NOTIFICATION_DB_USER",
    "NOTIFICATION_DB_PASSWORD",
    "MEDIA_DB_URL",
    "MEDIA_DB_USER",
    "MEDIA_DB_PASSWORD",
    "SUPABASE_URL",
    "SUPABASE_SECRET_KEY",
    "SUPABASE_JWKS_URI",
    "SUPABASE_JWT_ISSUER",
    "VNPAY_TMN_CODE",
    "VNPAY_HASH_SECRET",
    "VNPAY_RETURN_URL"
)

if (-not (Test-Path -LiteralPath $EnvFile -PathType Leaf)) {
    throw "Local env file not found: $EnvFile. Copy deploy/azure/.env.example to deploy/azure/.env and fill real values first."
}

$raw = Get-Content -LiteralPath $EnvFile -Raw -Encoding UTF8
if ([string]::IsNullOrWhiteSpace($raw)) {
    throw "Refusing to upload empty env file: $EnvFile"
}

# Normalize CRLF -> LF so Linux containers never see stray \r in values
$normalized = $raw -replace "`r`n", "`n" -replace "`r", "`n"

$parsed = @{}
$lineNo = 0
foreach ($line in ($normalized -split "`n")) {
    $lineNo++
    $trimmed = $line.Trim()
    if ([string]::IsNullOrEmpty($trimmed) -or $trimmed.StartsWith("#")) {
        continue
    }
    $eqIdx = $line.IndexOf("=")
    if ($eqIdx -lt 1) {
        throw "Invalid syntax in $EnvFile at line $lineNo (expected KEY=VALUE)."
    }
    $key = $line.Substring(0, $eqIdx).Trim()
    $val = $line.Substring($eqIdx + 1).Trim()
    if (($val.StartsWith('"') -and $val.EndsWith('"') -and $val.Length -ge 2) -or
        ($val.StartsWith("'") -and $val.EndsWith("'") -and $val.Length -ge 2)) {
        $val = $val.Substring(1, $val.Length - 2)
    }
    if ($key -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
        throw "Invalid environment variable name '$key' in $EnvFile at line $lineNo."
    }
    $parsed[$key] = $val
}

$missing = @()
$placeholders = @()
foreach ($k in $RequiredKeys) {
    if (-not $parsed.ContainsKey($k) -or [string]::IsNullOrWhiteSpace($parsed[$k])) {
        $missing += $k
        continue
    }
    $v = $parsed[$k]
    if ($v -match 'replace_with_|<neon-host>|<project-ref>|<aiven-redis-host>|<cloudamqp-host>|your-web-portal\.example\.com') {
        $placeholders += $k
    }
}

if ($missing.Count -gt 0) {
    throw "Missing required keys in ${EnvFile}: $($missing -join ', ')"
}
if ($placeholders.Count -gt 0) {
    throw "Unreplaced template placeholders detected for keys: $($placeholders -join ', ')"
}

if ($parsed.ContainsKey("GRAFANA_CLOUD_ENABLED") -and $parsed["GRAFANA_CLOUD_ENABLED"].Trim() -eq "true") {
    foreach ($gk in @("GRAFANA_CLOUD_PROMETHEUS_URL", "GRAFANA_CLOUD_PROMETHEUS_USERNAME", "GRAFANA_CLOUD_ACCESS_POLICY_TOKEN")) {
        if (-not $parsed.ContainsKey($gk) -or [string]::IsNullOrWhiteSpace($parsed[$gk])) {
            throw "GRAFANA_CLOUD_ENABLED=true requires $gk in $EnvFile"
        }
    }
    if ($parsed["GRAFANA_CLOUD_PROMETHEUS_URL"].Trim() -notmatch '^https://') {
        throw "GRAFANA_CLOUD_PROMETHEUS_URL must be an https:// endpoint in $EnvFile"
    }
    $tracesOn = $parsed.ContainsKey("GRAFANA_CLOUD_TRACES_ENABLED") -and $parsed["GRAFANA_CLOUD_TRACES_ENABLED"].Trim() -eq "true"
    $logsOn = $parsed.ContainsKey("GRAFANA_CLOUD_LOGS_ENABLED") -and $parsed["GRAFANA_CLOUD_LOGS_ENABLED"].Trim() -eq "true"
    if ($tracesOn -or $logsOn) {
        foreach ($ok in @("GRAFANA_CLOUD_OTLP_ENDPOINT", "GRAFANA_CLOUD_OTLP_USERNAME")) {
            if (-not $parsed.ContainsKey($ok) -or [string]::IsNullOrWhiteSpace($parsed[$ok])) {
                throw "GRAFANA_CLOUD_TRACES_ENABLED/LOGS_ENABLED requires $ok in $EnvFile"
            }
        }
        if ($parsed["GRAFANA_CLOUD_OTLP_ENDPOINT"].Trim() -notmatch '^https://') {
            throw "GRAFANA_CLOUD_OTLP_ENDPOINT must be an https:// endpoint in $EnvFile"
        }
    }
}

Write-Host "Validated $EnvFile ($($parsed.Count) keys; all $($RequiredKeys.Count) required keys present, 0 placeholders)." -ForegroundColor Green

$repoSlug = "$GitHubOwner/$GitHubRepo"
$null = & gh auth status 2>&1
if ($LASTEXITCODE -ne 0) {
    throw "GitHub CLI is not authenticated. Run 'gh auth login' first."
}

if ($PSCmdlet.ShouldProcess("$repoSlug (env: $GitHubEnvironment)", "Upload secret $SecretName from $EnvFile")) {
    # Pipe secret content via stdin — never pass secret content as a CLI argument
    $output = $normalized | & gh secret set $SecretName --env $GitHubEnvironment --repo $repoSlug 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "gh secret set $SecretName failed (exit $LASTEXITCODE): $($output -join "`n")"
    }
    Write-Host "[OK] Uploaded $SecretName to $repoSlug (environment: $GitHubEnvironment)." -ForegroundColor Green
} else {
    Write-Host "[Skipped] Upload of $SecretName to $repoSlug/$GitHubEnvironment (WhatIf)." -ForegroundColor Yellow
}
