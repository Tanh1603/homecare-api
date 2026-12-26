$ErrorActionPreference='Stop'
foreach ($file in 'observability/config.yaml','telemetry.yaml') {
    & "$PSScriptRoot/lab.ps1" apply -Manifest "$PSScriptRoot/$file"
}
foreach ($svc in 'loki','tempo','alloy') {
    kubectl --context k3d-homecare -n monitoring rollout status "deployment/$svc" --timeout=240s
    if ($LASTEXITCODE) { throw "$svc did not start" }
}
