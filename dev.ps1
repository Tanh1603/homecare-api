<#
.SYNOPSIS
    Idempotent Windows PowerShell developer workflow for HomeCare API + Observability.
.EXAMPLE
    .\dev.ps1 infra
    .\dev.ps1 app -EnvFile .env.dev
    .\dev.ps1 monitoring
    .\dev.ps1 telemetry
    .\dev.ps1 observability
    .\dev.ps1 full -EnvFile .env.dev
    .\dev.ps1 status
    .\dev.ps1 stop
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet("infra", "app", "monitoring", "telemetry", "observability", "full", "status", "stop", "down")]
    [string]$Command = "status",
    [string]$EnvFile = ".env.dev",
    [switch]$PurgeVolumes
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$repoRoot = $PSScriptRoot
Push-Location $repoRoot
try {
    function Ensure-Network([string]$Name = "homecare-shared") {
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

    switch ($Command) {
        "infra" {
            Ensure-Network
            docker compose -f compose.infra.yml up -d
        }
        "app" {
            Ensure-Network
            Require-EnvFile $EnvFile
            docker compose --env-file $EnvFile -f compose.app.yml up -d
        }
        "monitoring" {
            Ensure-Network
            docker compose -f compose.observability.yml --profile monitoring up -d
        }
        "telemetry" {
            Ensure-Network
            docker compose -f compose.observability.yml --profile telemetry up -d
        }
        "observability" {
            Ensure-Network
            docker compose -f compose.observability.yml --profile observability up -d
        }
        "full" {
            Ensure-Network
            Require-EnvFile $EnvFile
            docker compose -f compose.infra.yml up -d
            if ($LASTEXITCODE -ne 0) { throw "compose.infra.yml failed" }
            docker compose --env-file $EnvFile -f compose.app.yml up -d
            if ($LASTEXITCODE -ne 0) { throw "compose.app.yml failed" }
            docker compose -f compose.observability.yml --profile observability up -d
        }
        "status" {
            docker ps --filter "network=homecare-shared" --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"
        }
        "stop" {
            docker compose -f compose.observability.yml --profile observability stop 2>$null
            if (Test-Path $EnvFile) {
                docker compose --env-file $EnvFile -f compose.app.yml stop 2>$null
            }
            docker compose -f compose.infra.yml stop 2>$null
        }
        "down" {
            if ($PurgeVolumes) {
                Write-Warning "Destructive cleanup: removing containers and named volumes..."
                docker compose -f compose.observability.yml --profile observability down -v 2>$null
                if (Test-Path $EnvFile) { docker compose --env-file $EnvFile -f compose.app.yml down -v 2>$null }
                docker compose -f compose.infra.yml down -v 2>$null
            } else {
                docker compose -f compose.observability.yml --profile observability down 2>$null
                if (Test-Path $EnvFile) { docker compose --env-file $EnvFile -f compose.app.yml down 2>$null }
                docker compose -f compose.infra.yml down 2>$null
            }
        }
    }
} finally {
    Pop-Location
}
