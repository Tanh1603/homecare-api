<#
.SYNOPSIS
    Idempotent first-time bootstrap for Azure OIDC (User Assigned Managed Identity)
    and GitHub Environment (`azure-dev`) for HomeCare on Azure for Students.
.DESCRIPTION
    - Verifies `az login`, `gh auth status`, subscription, region policy, and VM vCPU quota.
    - Creates Resource Group + User Assigned Managed Identity + Federated Credential (OIDC, no client secret).
    - Assigns least-privilege RG-scoped role (`Contributor` on RG only; never Owner or subscription-wide).
    - Creates GitHub Environment `azure-dev` and sets non-secret environment variables.
    - Does NOT create any VM or paid compute resources.
    - Supports `-WhatIf` to preview every action without mutating Azure or GitHub.
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [string]$ResourceGroup = "rg-homecare-dev",
    [string]$Location = "southeastasia",
    [string]$VmName = "vm-homecare-dev",
    [string]$VmSize = "Standard_B4as_v2",
    [string]$IdentityName = "id-homecare-api-deploy-dev",
    [string]$GitHubOwner = "Tanh1603",
    [string]$GitHubRepo = "homecare-api",
    [string]$GitHubEnvironment = "azure-dev",
    [string]$AllowedBranch = "main"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Require-Command([string]$Name) {
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) {
        throw "Required CLI '$Name' is not installed or not in PATH."
    }
}

function Invoke-AzJson([string[]]$ArgsList) {
    $out = & az @ArgsList -o json 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "az $($ArgsList -join ' ') failed: $out"
    }
    if ([string]::IsNullOrWhiteSpace(($out | Out-String))) { return $null }
    return ($out | Out-String) | ConvertFrom-Json
}

Require-Command "az"
Require-Command "gh"

Write-Host "=== 1. Checking Azure CLI & GitHub CLI sessions ===" -ForegroundColor Cyan
$account = Invoke-AzJson @("account", "show")
$subId = $account.id
$tenantId = $account.tenantId
Write-Host "Azure Subscription : $($account.name) ($subId)"
Write-Host "Azure Tenant       : $tenantId"

& gh auth status | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "GitHub CLI is not authenticated. Run 'gh auth login' first."
}
Write-Host "GitHub Repo        : $GitHubOwner/$GitHubRepo (env: $GitHubEnvironment)"

Write-Host "`n=== 2. Checking region availability & vCPU quota ($Location / $VmSize) ===" -ForegroundColor Cyan
$locations = Invoke-AzJson @("account", "list-locations")
if (-not ($locations | Where-Object { $_.name -eq $Location })) {
    Write-Warning "Region '$Location' was not listed in account locations. Verify Azure for Students region policy before deploying VM."
}
try {
    $usages = Invoke-AzJson @("vm", "list-usage", "--location", $Location)
    $basv2 = $usages | Where-Object { $_.name.value -match "standardBSFamily|standardBasv2Family|cores" } | Select-Object -First 3
    foreach ($u in $basv2) {
        Write-Host "  Quota $($u.name.localizedValue): $($u.currentValue) / $($u.limit)"
    }
} catch {
    Write-Warning "Could not read VM usage quota for '$Location': $($_.Exception.Message)"
}

Write-Host "`n=== 3. Ensuring Resource Group '$ResourceGroup' in '$Location' ===" -ForegroundColor Cyan
$rgExists = (& az group exists --name $ResourceGroup).Trim()
if ($rgExists -ne "true") {
    if ($PSCmdlet.ShouldProcess($ResourceGroup, "Create Azure Resource Group in $Location")) {
        Invoke-AzJson @("group", "create", "--name", $ResourceGroup, "--location", $Location, "--tags", "project=homecare", "environment=dev") | Out-Null
        Write-Host "Created Resource Group: $ResourceGroup"
    }
} else {
    Write-Host "Resource Group already exists: $ResourceGroup"
}

Write-Host "`n=== 4. Ensuring User Assigned Managed Identity '$IdentityName' (OIDC) ===" -ForegroundColor Cyan
$identity = $null
try {
    $identity = Invoke-AzJson @("identity", "show", "--resource-group", $ResourceGroup, "--name", $IdentityName)
} catch {
    $identity = $null
}

if (-not $identity) {
    if ($PSCmdlet.ShouldProcess($IdentityName, "Create User Assigned Managed Identity in $ResourceGroup")) {
        try {
            $identity = Invoke-AzJson @("identity", "create", "--resource-group", $ResourceGroup, "--name", $IdentityName, "--location", $Location)
            Write-Host "Created Managed Identity: $IdentityName"
        } catch {
            Write-Warning "Permission denied creating Managed Identity. Manual step: Azure Portal -> Managed Identities -> Create '$IdentityName' in '$ResourceGroup'."
            throw
        }
    }
} else {
    Write-Host "Managed Identity already exists: $IdentityName"
}

$clientId = if ($identity) { $identity.clientId } else { "<pending-whatif>" }
$principalId = if ($identity) { $identity.principalId } else { "<pending-whatif>" }

Write-Host "`n=== 5. Ensuring Federated Identity Credential for GitHub Actions OIDC ===" -ForegroundColor Cyan
$fedName = "github-$GitHubRepo-$GitHubEnvironment"
$subject = "repo:${GitHubOwner}/${GitHubRepo}:environment:${GitHubEnvironment}"
if ($PSCmdlet.ShouldProcess($fedName, "Create/verify OIDC federated credential for $subject")) {
    $existingFeds = Invoke-AzJson @("identity", "federated-credential", "list", "--identity-name", $IdentityName, "--resource-group", $ResourceGroup)
    if (-not ($existingFeds | Where-Object { $_.name -eq $fedName })) {
        Invoke-AzJson @(
            "identity", "federated-credential", "create",
            "--name", $fedName,
            "--identity-name", $IdentityName,
            "--resource-group", $ResourceGroup,
            "--issuer", "https://token.actions.githubusercontent.com",
            "--subject", $subject,
            "--audience", "api://AzureADTokenExchange"
        ) | Out-Null
        Write-Host "Created Federated Credential: $fedName ($subject)"
    } else {
        Write-Host "Federated Credential already exists: $fedName"
    }
}

Write-Host "`n=== 6. Assigning Resource-Group-scoped Role (Contributor on $ResourceGroup only) ===" -ForegroundColor Cyan
$rgScope = "/subscriptions/$subId/resourceGroups/$ResourceGroup"
if ($PSCmdlet.ShouldProcess($rgScope, "Assign Contributor role to $IdentityName (RG-scoped, never Owner)")) {
    try {
        $existingRoles = Invoke-AzJson @("role", "assignment", "list", "--assignee-object-id", $principalId, "--scope", $rgScope)
        if (-not ($existingRoles | Where-Object { $_.roleDefinitionName -eq "Contributor" })) {
            Invoke-AzJson @(
                "role", "assignment", "create",
                "--assignee-object-id", $principalId,
                "--assignee-principal-type", "ServicePrincipal",
                "--role", "Contributor",
                "--scope", $rgScope
            ) | Out-Null
            Write-Host "Assigned Contributor on $rgScope"
        } else {
            Write-Host "Contributor role already assigned on $rgScope"
        }
    } catch {
        Write-Warning "Missing permission to assign RBAC role (requires Owner or User Access Administrator on $ResourceGroup)."
        Write-Host "Manual step: Azure Portal -> Resource Group '$ResourceGroup' -> Access control (IAM) -> Add role assignment -> Contributor -> Managed identity '$IdentityName'."
    }
}

Write-Host "`n=== 7. Configuring GitHub Environment '$GitHubEnvironment' & non-secret Variables ===" -ForegroundColor Cyan
if ($PSCmdlet.ShouldProcess("$GitHubOwner/$GitHubRepo/$GitHubEnvironment", "Create GitHub Environment and set OIDC/Azure variables")) {
    try {
        $envPayload = @{
            deployment_branch_policy = @{
                protected_branches     = $false
                custom_branch_policies = $true
            }
        } | ConvertTo-Json -Compress
        $envPayload | & gh api --method PUT "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment" --input - | Out-Null
        @{ name = $AllowedBranch; type = "branch" } | ConvertTo-Json -Compress |
            & gh api --method POST "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment/deployment-branch-policies" --input - 2>$null | Out-Null

        $vars = @{
            AZURE_CLIENT_ID       = $clientId
            AZURE_TENANT_ID       = $tenantId
            AZURE_SUBSCRIPTION_ID = $subId
            AZURE_RESOURCE_GROUP  = $ResourceGroup
            AZURE_VM_NAME         = $VmName
            AZURE_LOCATION        = $Location
        }
        foreach ($kv in $vars.GetEnumerator()) {
            & gh variable set $kv.Key --env $GitHubEnvironment --repo "$GitHubOwner/$GitHubRepo" --body $kv.Value | Out-Null
            Write-Host "  Set GitHub env var: $($kv.Key)"
        }
    } catch {
        Write-Warning "Could not configure GitHub Environment (requires repo admin permission)."
        Write-Host "Manual step: GitHub -> $GitHubOwner/$GitHubRepo -> Settings -> Environments -> New environment '$GitHubEnvironment' -> restrict branch '$AllowedBranch' -> add variables AZURE_CLIENT_ID, AZURE_TENANT_ID, AZURE_SUBSCRIPTION_ID, AZURE_RESOURCE_GROUP, AZURE_VM_NAME."
    }
}

Write-Host "`nBootstrap complete (no VM or paid compute created). Next step: review deploy/azure/README.md to run Bicep what-if." -ForegroundColor Green
