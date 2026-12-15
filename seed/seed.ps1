<#
.SYNOPSIS
Minimal DEV seed, baseline backup, and explicit safe restore entrypoint for HomeCare.

.DESCRIPTION
Reuses pure-stdlib Python scripts under seed/scripts/ without depending on homecare-ai-agent/.venv.
Supports: validate, provision, journeys, status, backup, backups, restore.
Never commits secrets, never runs automatically at startup, and never touches TEST (homecare-e2e).
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [ValidateSet("validate", "provision", "journeys", "status", "verify", "backup", "backups", "restore", "reset", "rebuild", "media-audit", "media-cleanup")]
    [string]$Command,

    [string]$Name = "",
    [string]$EnvFile = "",
    [switch]$Force,
    [switch]$Clean,
    [switch]$ConfirmDevRestore,
    [switch]$ConfirmDevReset,
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$seedDir = $PSScriptRoot
$scriptsDir = Join-Path $seedDir "scripts"
if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $EnvFile = Join-Path $seedDir ".env.dev"
}

function Resolve-SeedPython {
    if ($env:SEED_PYTHON_EXE -and (Test-Path $env:SEED_PYTHON_EXE)) {
        return $env:SEED_PYTHON_EXE
    }
    foreach ($candidate in @("python", "python3")) {
        $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
        if ($cmd) { return $cmd.Source }
    }
    $pyLauncher = Get-Command "py" -ErrorAction SilentlyContinue
    if ($pyLauncher) { return $pyLauncher.Source }
    throw "Python 3 executable not found. Install Python 3 or set SEED_PYTHON_EXE."
}

function Import-SeedEnvFile([string]$Path) {
    if (-not (Test-Path $Path)) { return }
    foreach ($rawLine in (Get-Content -Path $Path -Encoding UTF8)) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith("#")) { continue }
        $idx = $line.IndexOf("=")
        if ($idx -lt 1) { continue }
        $key = $line.Substring(0, $idx).Trim()
        $val = $line.Substring($idx + 1).Trim().Trim("'").Trim('"')
        # Process environment variables take precedence over .env.dev defaults
        if ([string]::IsNullOrEmpty([Environment]::GetEnvironmentVariable($key))) {
            [Environment]::SetEnvironmentVariable($key, $val)
        }
    }
}

$pythonExe = Resolve-SeedPython
$pyPrefix = if ([System.IO.Path]::GetFileNameWithoutExtension($pythonExe) -ieq "py") { @("-3") } else { @() }

Import-SeedEnvFile $EnvFile

switch ($Command) {
    "validate" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "validate_catalog.py")
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        & $pythonExe @pyPrefix -m unittest discover -s (Join-Path $seedDir "tests") -v
        exit $LASTEXITCODE
    }
    "provision" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "seed_dev.py")
        exit $LASTEXITCODE
    }
    "journeys" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "demo_journeys.py")
        exit $LASTEXITCODE
    }
    "status" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "dev_backup_restore.py") status
        exit $LASTEXITCODE
    }
    "backups" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "dev_backup_restore.py") backups
        exit $LASTEXITCODE
    }
    "backup" {
        if ([string]::IsNullOrWhiteSpace($Name)) {
            throw "Command 'backup' requires -Name <backup-name> (e.g. -Name baseline-v1)."
        }
        $argsList = @($pyPrefix + @((Join-Path $scriptsDir "dev_backup_restore.py"), "backup", "--name", $Name))
        if ($Force) { $argsList += "--force" }
        & $pythonExe @argsList
        exit $LASTEXITCODE
    }
    "restore" {
        if ([string]::IsNullOrWhiteSpace($Name)) {
            throw "Command 'restore' requires -Name <backup-name> (e.g. -Name baseline-v2)."
        }
        $argsList = @($pyPrefix + @((Join-Path $scriptsDir "dev_backup_restore.py"), "restore", "--name", $Name))
        if ($ConfirmDevRestore) { $argsList += "--confirm-dev-restore" }
        & $pythonExe @argsList
        exit $LASTEXITCODE
    }
    "verify" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "dev_backup_restore.py") verify
        exit $LASTEXITCODE
    }
    "reset" {
        $argsList = @($pyPrefix + @((Join-Path $scriptsDir "dev_backup_restore.py"), "reset"))
        if (-not [string]::IsNullOrWhiteSpace($Name)) { $argsList += @("--name", $Name) }
        if ($Clean) { $argsList += "--clean" }
        if ($ConfirmDevReset) { $argsList += "--confirm-dev-reset" }
        & $pythonExe @argsList
        exit $LASTEXITCODE
    }
    "rebuild" {
        $argsList = @($pyPrefix + @((Join-Path $scriptsDir "dev_backup_restore.py"), "rebuild"))
        if (-not [string]::IsNullOrWhiteSpace($Name)) { $argsList += @("--name", $Name) }
        if ($ConfirmDevReset) { $argsList += "--confirm-dev-reset" }
        & $pythonExe @argsList
        exit $LASTEXITCODE
    }
    "media-audit" {
        & $pythonExe @pyPrefix (Join-Path $scriptsDir "dev_backup_restore.py") media-audit
        exit $LASTEXITCODE
    }
    "media-cleanup" {
        $argsList = @($pyPrefix + @((Join-Path $scriptsDir "dev_backup_restore.py"), "media-cleanup"))
        if ($DryRun -or $true) { $argsList += "--dry-run" }
        & $pythonExe @argsList
        exit $LASTEXITCODE
    }
}
