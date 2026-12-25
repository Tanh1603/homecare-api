param([string]$Scenario='smoke',[ValidateSet('compose','k8s')]$Target='k8s',[switch]$AllowLocalWrites)
$ErrorActionPreference='Stop'
Push-Location $PSScriptRoot
try {
    $cases=switch ($Scenario) {
        baseline { 'smoke','catalog','search','mixed' }
        all { 'smoke','catalog','search','mixed','stress','spike','soak' }
        default { $Scenario }
    }
    if ($AllowLocalWrites) {
        if ($Target -ne 'k8s') { throw 'Write benchmarks require -Target k8s (isolated local k3d cluster)' }
        $dbUrls = kubectl --context k3d-homecare -n homecare get deploy -o jsonpath='{.items[*].spec.template.spec.containers[*].env[?(@.name=="DB_URL")].value}' 2>&1
        if ($LASTEXITCODE -ne 0) { throw "Preflight failed: cannot verify isolated k3d-homecare cluster ($dbUrls)" }
        if ($dbUrls -match 'neon\.tech|supabase\.co|azure\.com') {
            throw "Preflight refused: target cluster DB_URL points to a remote/cloud database ($dbUrls)"
        }
    }
    $run=[guid]::NewGuid().ToString('N')
    New-Item -ItemType Directory "reports/$run" | Out-Null
    foreach ($case in $cases) {
        if ($case -cnotmatch '^(smoke|baseline|load|catalog|search|mixed|booking|commerce|breakpoint|stress|spike|soak|autoscaling|recovery)$') { throw 'Unknown scenario' }
        $prefix="reports/$run/$Target-$case"
        $writes=if ($AllowLocalWrites) {'local-only'} else {'disabled'}
        k6 run -e "HC_RUN=$run" -e "HC_TARGET=$Target" -e "HC_CASE=$case" -e "HC_WRITES=$writes" --summary-export "$prefix.json" --out "csv=$prefix.csv" --out "web-dashboard=export=$prefix.html&port=-1" run.js
        if ($LASTEXITCODE) { throw "$case failed, see $prefix" }
    }
} finally { Pop-Location }
