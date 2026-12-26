$ErrorActionPreference='Stop'
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts --force-update
if ($LASTEXITCODE) { throw 'Helm repository unavailable' }
helm upgrade --install lab prometheus-community/kube-prometheus-stack --namespace monitoring --kube-context k3d-homecare -f "$PSScriptRoot/monitoring.values" --wait --timeout 10m
if ($LASTEXITCODE) { throw 'Monitoring install failed' }
& "$PSScriptRoot/lab.ps1" apply -Manifest "$PSScriptRoot/observability/resources.yaml"
