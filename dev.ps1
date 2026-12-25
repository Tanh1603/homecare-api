<#
.SYNOPSIS
    Idempotent Windows PowerShell developer workflow for HomeCare API + Observability.
.EXAMPLE
    .\dev.ps1 infra -EnvFile .env.dev
    .\dev.ps1 app -EnvFile .env.dev
    .\dev.ps1 monitoring -EnvFile .env.dev
    .\dev.ps1 telemetry -EnvFile .env.dev
    .\dev.ps1 observability -EnvFile .env.dev
    .\dev.ps1 full -EnvFile .env.dev
    .\dev.ps1 status -EnvFile .env.dev
    .\dev.ps1 logs -Service gateway -EnvFile .env.dev
    .\dev.ps1 stop -EnvFile .env.dev
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet("infra", "app", "monitoring", "telemetry", "observability", "full", "status", "logs", "stop", "down")]
    [string]$Command = "status",
    [string]$EnvFile = ".env.dev",
    [string]$Service = "",
    [int]$Lines = 100,
    [switch]$Follow,
    [switch]$PurgeVolumes
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$repoRoot = $PSScriptRoot
Push-Location $repoRoot
try {
    function Get-NetworkName([string]$Path) {
        if (-not [string]::IsNullOrWhiteSpace($env:HOMECARE_NETWORK_NAME)) { return $env:HOMECARE_NETWORK_NAME }
        if (Test-Path $Path) {
            $line = Get-Content $Path | Where-Object { $_ -match '^\s*HOMECARE_NETWORK_NAME=' } | Select-Object -Last 1
            if ($line) {
                $val = ($line -split '=', 2)[1].Trim().Trim('"').Trim("'")
                if (-not [string]::IsNullOrWhiteSpace($val)) { return $val }
            }
        }
        return "homecare-shared"
    }

    function Ensure-Network([string]$Name) {
        docker network inspect $Name 2>$null | Out-Null
        if ($LASTEXITCODE -ne 0) {
            docker network create $Name | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Failed to create Docker network '$Name'" }
        }
    }

    function Require-EnvFile([string]$Path) {
        if (-not (Test-Path $Path)) {
            throw "Missing environment file '$Path'. Copy .env.dev.example to .env.dev first (never commit real secrets)."
        }
    }

    function Invoke-Compose([string]$Path, [string[]]$ComposeArgs) {
        if (Test-Path $Path) {
            docker compose --env-file $Path @ComposeArgs
        } else {
            docker compose @ComposeArgs
        }
        if ($LASTEXITCODE -ne 0) { throw "docker compose failed: $($ComposeArgs -join ' ')" }
    }

    $networkName = Get-NetworkName $EnvFile

    switch ($Command) {
        "infra" {
            Ensure-Network $networkName
            Invoke-Compose $EnvFile @("-f", "compose.infra.yml", "up", "-d")
        }
        "app" {
            Require-EnvFile $EnvFile
            Ensure-Network $networkName
            Invoke-Compose $EnvFile @("-f", "compose.app.yml", "up", "-d")
        }
        "monitoring" {
            Ensure-Network $networkName
            Invoke-Compose $EnvFile @("-f", "compose.observability.yml", "--profile", "monitoring", "up", "-d")
        }
        "telemetry" {
            Ensure-Network $networkName
            Invoke-Compose $EnvFile @("-f", "compose.observability.yml", "--profile", "telemetry", "up", "-d")
        }
        "observability" {
            Ensure-Network $networkName
            Invoke-Compose $EnvFile @("-f", "compose.observability.yml", "--profile", "observability", "up", "-d")
        }
        "full" {
            Require-EnvFile $EnvFile
            Ensure-Network $networkName
            Invoke-Compose $EnvFile @("-f", "compose.infra.yml", "up", "-d")
            Invoke-Compose $EnvFile @("-f", "compose.app.yml", "up", "-d")
            Invoke-Compose $EnvFile @("-f", "compose.observability.yml", "--profile", "observability", "up", "-d")
        }
        "status" {
            docker ps --filter "network=$networkName" --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"
        }
        "logs" {
            if ([string]::IsNullOrWhiteSpace($Service)) { throw "Specify -Service <name> (e.g. gateway, provider-service, prometheus)." }
            $logArgs = @("-f", "compose.app.yml", "logs", "--tail", "$Lines")
            if ($Follow) { $logArgs += "-f" }
            $logArgs += $Service
            Invoke-Compose $EnvFile $logArgs
        }
        "stop" {
            if (Test-Path $EnvFile) {
                docker compose --env-file $EnvFile -f compose.observability.yml --profile observability stop 2>$null
                docker compose --env-file $EnvFile -f compose.app.yml stop 2>$null
                docker compose --env-file $EnvFile -f compose.infra.yml stop 2>$null
            } else {
                docker compose -f compose.observability.yml --profile observability stop 2>$null
                docker compose -f compose.infra.yml stop 2>$null
            }
        }
        "down" {
            $downArgs = if ($PurgeVolumes) { @("down", "-v") } else { @("down") }
            if ($PurgeVolumes) { Write-Warning "Destructive cleanup: removing containers and named volumes..." }
            if (Test-Path $EnvFile) {
                docker compose --env-file $EnvFile -f compose.observability.yml --profile observability @downArgs 2>$null
                docker compose --env-file $EnvFile -f compose.app.yml @downArgs 2>$null
                docker compose --env-file $EnvFile -f compose.infra.yml @downArgs 2>$null
            } else {
                docker compose -f compose.observability.yml --profile observability @downArgs 2>$null
                docker compose -f compose.infra.yml @downArgs 2>$null
            }
        }
    }
} finally {
    Pop-Location
}
