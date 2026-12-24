$ErrorActionPreference='Stop'
$source=Resolve-Path "$PSScriptRoot/../../e2e/scripts/e2e_jwks_server.py"
kubectl --context k3d-homecare -n homecare-infra create configmap auth-code "--from-file=e2e_jwks_server.py=$source" --dry-run=client -o yaml |
    kubectl --context k3d-homecare -n homecare-infra apply -f -
if ($LASTEXITCODE) { throw 'Could not provision lab-only issuer' }
& "$PSScriptRoot/lab.ps1" apply -Manifest "$PSScriptRoot/auth.yaml"
kubectl --context k3d-homecare -n homecare-infra rollout status deployment/auth --timeout=120s
if ($LASTEXITCODE) { throw 'Issuer is not ready' }
