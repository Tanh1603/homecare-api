<#
.SYNOPSIS
    Render, apply, or rollback a Kubernetes Kustomize overlay with a verified immutable image tag.
    Refuses placeholder tags (`REPLACE_IMAGE_TAG`, `sha-000000000000`, `latest`).
.EXAMPLE
    .\apply-kustomize.ps1 -Overlay local -Tag lab-001 -DryRun
    .\apply-kustomize.ps1 -Overlay prod -Tag sha-1bc8d44f2d30 -DryRun
    .\apply-kustomize.ps1 -Overlay prod -Rollback -KubeContext aks-homecare
#>
[CmdletBinding()]
param(
    [ValidateSet("local", "test", "prod")]
    [string]$Overlay = "local",
    [string]$Tag = "",
    [string]$RegistryOwner = "tanh1603",
    [switch]$DryRun,
    [switch]$Rollback,
    [string]$KubeContext = "k3d-homecare"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ($Rollback) {
    kubectl --context $KubeContext -n homecare rollout undo deployment
    if ($LASTEXITCODE -ne 0) { throw "kubectl rollout undo failed." }
    kubectl --context $KubeContext -n homecare rollout status deployment --timeout=300s
    if ($LASTEXITCODE -ne 0) { throw "Rollback rollout status check failed." }
    Write-Output "[OK] Rolled back homecare deployments on context '$KubeContext'."
    exit 0
}

if ([string]::IsNullOrWhiteSpace($Tag) -or $Tag -in @("latest", "REPLACE_IMAGE_TAG", "sha-000000000000") -or $Tag -notmatch '^[a-z0-9][a-z0-9._-]{0,90}$') {
    throw "Refused: invalid or placeholder image tag '$Tag'. Pass a local build tag (e.g. lab-001) or pinned GHCR sha tag (e.g. sha-abcdef123456)."
}

$overlayDir = Join-Path $PSScriptRoot "overlays/$Overlay"
if (-not (Test-Path $overlayDir)) { throw "Overlay not found: $overlayDir" }

$rendered = kubectl kustomize $overlayDir
if ($LASTEXITCODE -ne 0) { throw "kubectl kustomize failed for overlay '$Overlay'" }

$renderedText = ($rendered -join "`n") -replace 'ghcr\.io/tanh1603/homecare-([a-z-]+):REPLACE_IMAGE_TAG', "ghcr.io/$RegistryOwner/homecare-`$1:$Tag"
if ($renderedText -match 'REPLACE_IMAGE_TAG|sha-000000000000') {
    throw "Refused: unresolved image placeholder remained in rendered manifests."
}

if ($DryRun) {
    $renderedText | kubectl --context $KubeContext apply --dry-run=client -f -
    if ($LASTEXITCODE -ne 0) { throw "Client dry-run validation failed." }
    Write-Output "[OK] Rendered and client-validated overlay '$Overlay' with tag '$Tag'."
    exit 0
}

if ($Overlay -eq "prod") {
    foreach ($sec in @("homecare-app-secrets", "ghcr-pull-secret")) {
        kubectl --context $KubeContext -n homecare get secret $sec -o name | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Refused: required prod Secret '$sec' missing in namespace 'homecare'. Sync from Azure Key Vault before applying."
        }
    }
}

$renderedText | kubectl --context $KubeContext apply -f -
if ($LASTEXITCODE -ne 0) { throw "kubectl apply failed for overlay '$Overlay'." }
kubectl --context $KubeContext -n homecare rollout status deployment --timeout=300s
if ($LASTEXITCODE -ne 0) { throw "Deployment rollout failed after applying overlay '$Overlay'." }
Write-Output "[OK] Applied and verified overlay '$Overlay' with tag '$Tag'."
