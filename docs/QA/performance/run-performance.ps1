param(
    [string]$Scenario = 'smoke',
    [ValidateSet('compose', 'compose-test', 'k8s')][string]$Target = 'k8s',
    [switch]$AllowLocalWrites
)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $cases = switch ($Scenario) {
        baseline { 'smoke', 'catalog', 'search', 'mixed' }
        all { 'smoke', 'catalog', 'search', 'mixed', 'stress', 'spike', 'soak' }
        default { $Scenario }
    }
    if ($AllowLocalWrites) {
        if ($Target -eq 'compose') {
            throw 'Write benchmarks cannot target DEV compose (:8080). Use -Target compose-test (isolated :18081) or -Target k8s.'
        }
        python bench.py preflight --target $Target --allow-writes
        if ($LASTEXITCODE) { throw "$Target write preflight failed" }
    }
    $run = [guid]::NewGuid().ToString('N')
    New-Item -ItemType Directory "reports/$run" | Out-Null
    foreach ($case in $cases) {
        if ($case -cnotmatch '^(smoke|baseline|load|catalog|search|mixed|mixed_rw|booking|commerce|breakpoint|breakpoint_rw|stress|spike|soak|autoscaling|recovery)$') {
            throw "Unknown scenario: $case"
        }
        $prefix = "reports/$run/$Target-$case"
        $writes = if ($AllowLocalWrites) { 'local-only' } else { 'disabled' }
        k6 run -e "HC_RUN=$run" -e "HC_TARGET=$Target" -e "HC_CASE=$case" -e "HC_WRITES=$writes" --summary-export "$prefix.json" --out "csv=$prefix.csv" --out "web-dashboard=export=$prefix.html&port=-1" run.js
        if ($LASTEXITCODE) { throw "$case failed, see $prefix" }
    }
} finally { Pop-Location }
