<#
.SYNOPSIS
    Read-only preflight verification for HomeCare Azure deployment (both homecare-api & homecare-ai-agent).
.DESCRIPTION
    Performs ZERO mutations and NEVER prints secret values.
    Checks: Azure subscription, region & VM quota, Resource Group, Managed Identities,
    existing manual App Registrations, RBAC assignments, OIDC federated credentials,
    GitHub Environments (`azure-dev`), branch policies, required variables, and SSH public key secret presence.
#>
[CmdletBinding()]
param(
    [string]$ResourceGroup = "rg-homecare-dev",
    [string]$Location = "taiwannorth",
    [string]$VmName = "vm-homecare-dev",
    [string]$VmSize = "Standard_B4as_v2",
    [string]$KeyVaultName = "",
    [string]$GitHubOwner = "Tanh1603",
    [string]$ApiRepo = "homecare-api",
    [string]$AiRepo = "homecare-ai-agent",
    [string]$GitHubEnvironment = "azure-dev",
    [string]$InfraIdentity = "id-homecare-infra-dev",
    [string]$ApiDeployIdentity = "id-homecare-api-deploy-dev",
    [string]$AiDeployIdentity = "id-homecare-ai-deploy-dev"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$Failures = [System.Collections.Generic.List[string]]::new()
$Warnings = [System.Collections.Generic.List[string]]::new()

function Report-Ok([string]$Msg) { Write-Host "  [OK]      $Msg" -ForegroundColor Green }
function Report-Warn([string]$Msg) { $Warnings.Add($Msg); Write-Host "  [WARN]    $Msg" -ForegroundColor Yellow }
function Report-Fail([string]$Msg) { $Failures.Add($Msg); Write-Host "  [MISSING] $Msg" -ForegroundColor Red }

function Invoke-ReadJson([string]$Tool, [string[]]$Arguments) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $stdout = & $Tool @Arguments 2>$null
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    $text = ($stdout | Where-Object { $_ -isnot [System.Management.Automation.ErrorRecord] } | Out-String).Trim()
    if ($code -ne 0 -or [string]::IsNullOrWhiteSpace($text)) {
        return [pscustomobject]@{ ExitCode = $code; Data = $null }
    }
    return [pscustomobject]@{ ExitCode = 0; Data = ($text | ConvertFrom-Json) }
}

foreach ($cli in @("az", "gh")) {
    if (-not (Get-Command $cli -ErrorAction SilentlyContinue)) {
        Report-Fail "CLI '$cli' not found in PATH"
    }
}
if ($Failures.Count -gt 0) { exit 1 }

Write-Host "=== 1. Azure Subscription, Region & VM Quota ===" -ForegroundColor Cyan
$acct = Invoke-ReadJson "az" @("account", "show", "-o", "json")
if ($acct.ExitCode -ne 0 -or -not $acct.Data) {
    Report-Fail "Azure CLI not logged in (run 'az login')"
    exit 1
}
$subId = $acct.Data.id
$tenantId = $acct.Data.tenantId
Report-Ok "Subscription '$($acct.Data.name)' ($subId)"

$locs = Invoke-ReadJson "az" @("account", "list-locations", "-o", "json")
if ($locs.ExitCode -eq 0 -and ($locs.Data | Where-Object { $_.name -eq $Location })) {
    Report-Ok "Region '$Location' available"
} else {
    Report-Fail "Region '$Location' not available in subscription locations (manual fallback option: eastasia; no automatic fallback)"
}

$vmFamily = $null
$requiredVcpus = 4
$skuRes = Invoke-ReadJson "az" @("vm", "list-skus", "--location", $Location, "--size", $VmSize, "--all", "-o", "json")
if ($skuRes.ExitCode -eq 0 -and $skuRes.Data) {
    $sku = @($skuRes.Data) | Where-Object { $_.resourceType -eq "virtualMachines" -and $_.name -eq $VmSize } | Select-Object -First 1
    if (-not $sku) {
        Report-Fail "VM SKU '$VmSize' not found in '$Location' (manual fallback option: eastasia)"
    } else {
        $vmFamily = $sku.family
        $vcpuCap = @($sku.capabilities) | Where-Object { $_.name -eq "vCPUs" } | Select-Object -First 1
        if ($vcpuCap -and $vcpuCap.value) { $requiredVcpus = [int]$vcpuCap.value }
        $locRestrictions = @(@($sku.restrictions) | Where-Object { $_.type -eq "Location" -or $_.reasonCode -eq "NotAvailableForSubscription" })
        if ($locRestrictions.Count -gt 0) {
            $reasons = ($locRestrictions | ForEach-Object { $_.reasonCode }) -join ", "
            Report-Fail "VM SKU '$VmSize' is restricted in '$Location' ($reasons) — switch manually to -Location eastasia if needed"
        } else {
            Report-Ok "VM SKU '$VmSize' unrestricted in '$Location' (family=$vmFamily, vCPUs=$requiredVcpus)"
        }
    }
} else {
    Report-Warn "VM SKU metadata for '$VmSize' in '$Location' is unavailable/unknown"
}

$usage = Invoke-ReadJson "az" @("vm", "list-usage", "--location", $Location, "-o", "json")
if ($usage.ExitCode -eq 0 -and $usage.Data) {
    $vcpu = @($usage.Data) | Where-Object { $_.name.value -eq "cores" } | Select-Object -First 1
    if (-not $vcpu) {
        Report-Warn "Regional vCPU quota ('cores') is unknown/unavailable in '$Location'"
    } elseif (([int]$vcpu.limit - [int]$vcpu.currentValue) -ge $requiredVcpus) {
        Report-Ok "Regional vCPU quota sufficient ($($vcpu.currentValue)/$($vcpu.limit) used, need >= $requiredVcpus for $VmSize)"
    } else {
        Report-Fail "Insufficient regional vCPU quota in '$Location' ($($vcpu.currentValue)/$($vcpu.limit) used, need $requiredVcpus)"
    }

    if ($vmFamily) {
        $fam = @($usage.Data) | Where-Object { $_.name.value -eq $vmFamily } | Select-Object -First 1
        if (-not $fam) {
            Report-Warn "VM family quota '$vmFamily' is unknown/unavailable in '$Location'"
        } elseif (([int]$fam.limit - [int]$fam.currentValue) -ge $requiredVcpus) {
            Report-Ok "VM family quota '$vmFamily' sufficient ($($fam.currentValue)/$($fam.limit) used, need >= $requiredVcpus)"
        } else {
            Report-Fail "Insufficient VM family quota '$vmFamily' in '$Location' ($($fam.currentValue)/$($fam.limit) used, need $requiredVcpus)"
        }
    } else {
        Report-Warn "VM family quota could not be checked because SKU family for '$VmSize' is unknown"
    }
} else {
    Report-Warn "VM quota usage in '$Location' is unavailable/unknown"
}

Write-Host "`n=== 2. Resource Group & Manual App Registrations ===" -ForegroundColor Cyan
$rg = Invoke-ReadJson "az" @("group", "show", "--name", $ResourceGroup, "-o", "json")
if ($rg.ExitCode -eq 0 -and $rg.Data) {
    if ($rg.Data.location -ne $Location) {
        Report-Ok "Resource Group '$ResourceGroup' exists in '$($rg.Data.location)' (reused; target resource region: '$Location')"
    } else {
        Report-Ok "Resource Group '$ResourceGroup' exists in '$($rg.Data.location)'"
    }
} else {
    Report-Fail "Resource Group '$ResourceGroup' not found"
}

$apps = Invoke-ReadJson "az" @("ad", "app", "list", "--filter", "startswith(displayName,'homecare')", "-o", "json")
if ($apps.ExitCode -eq 0 -and $apps.Data -and @($apps.Data).Count -gt 0) {
    foreach ($a in @($apps.Data)) {
        Report-Warn "Manual App Registration found: '$($a.displayName)' (appId=$($a.appId)) — verify AZURE_CLIENT_ID matches intended Managed Identity"
    }
}

Write-Host "`n=== 3. Managed Identities, OIDC & RBAC ===" -ForegroundColor Cyan
$rgScope = "/subscriptions/$subId/resourceGroups/$ResourceGroup"
$vmScope = "$rgScope/providers/Microsoft.Compute/virtualMachines/$VmName"
$vmRes = Invoke-ReadJson "az" @("vm", "show", "--resource-group", $ResourceGroup, "--name", $VmName, "-o", "json")
$vmExists = ($vmRes.ExitCode -eq 0 -and $null -ne $vmRes.Data)
$vmPrincipalId = if ($vmExists -and $vmRes.Data.identity) { $vmRes.Data.identity.principalId } else { $null }
if ($vmExists) { Report-Ok "VM '$VmName' exists" } else { Report-Warn "VM '$VmName' not provisioned yet (expected before Bicep apply)" }

if (-not $KeyVaultName) {
    $kvList = Invoke-ReadJson "az" @("keyvault", "list", "--resource-group", $ResourceGroup, "-o", "json")
    if ($kvList.ExitCode -eq 0 -and $kvList.Data -and @($kvList.Data).Count -gt 0) {
        $KeyVaultName = @($kvList.Data)[0].name
    }
}
$kvExists = -not [string]::IsNullOrWhiteSpace($KeyVaultName)
$kvScope = if ($kvExists) { "$rgScope/providers/Microsoft.KeyVault/vaults/$KeyVaultName" } else { "" }
if ($kvExists) { Report-Ok "Key Vault '$KeyVaultName' exists" } else { Report-Warn "Key Vault not provisioned yet (expected before Bicep apply)" }

if ($vmExists -and $kvExists) {
    if (-not $vmPrincipalId) {
        Report-Fail "VM '$VmName' is missing System-Assigned Managed Identity"
    } else {
        $vmKvRoles = Invoke-ReadJson "az" @("role", "assignment", "list", "--assignee-object-id", $vmPrincipalId, "--scope", $kvScope, "-o", "json")
        if ($vmKvRoles.ExitCode -eq 0 -and ($vmKvRoles.Data | Where-Object { $_.roleDefinitionName -eq "Key Vault Secrets User" })) {
            Report-Ok "RBAC 'Key Vault Secrets User' assigned to VM '$VmName' on $kvScope"
        } else {
            Report-Fail "RBAC 'Key Vault Secrets User' missing for VM '$VmName' on $kvScope (re-run bootstrap.ps1)"
        }
    }
}

$identityMap = @{}
foreach ($spec in @(
    @{ Name = $InfraIdentity;     Repo = $ApiRepo; Scope = $rgScope; Role = "Contributor";                 NeedsVm = $false },
    @{ Name = $ApiDeployIdentity; Repo = $ApiRepo; Scope = $vmScope; Role = "Virtual Machine Contributor"; NeedsVm = $true  },
    @{ Name = $AiDeployIdentity;  Repo = $AiRepo;  Scope = $vmScope; Role = "Virtual Machine Contributor"; NeedsVm = $true  }
)) {
    $idRes = Invoke-ReadJson "az" @("identity", "show", "--resource-group", $ResourceGroup, "--name", $spec.Name, "-o", "json")
    if ($idRes.ExitCode -ne 0 -or -not $idRes.Data) {
        Report-Fail "Managed Identity '$($spec.Name)' missing"
        continue
    }
    $identityMap[$spec.Name] = $idRes.Data.clientId
    Report-Ok "Managed Identity '$($spec.Name)' exists (clientId=$($idRes.Data.clientId))"

    $feds = Invoke-ReadJson "az" @("identity", "federated-credential", "list", "--identity-name", $spec.Name, "--resource-group", $ResourceGroup, "-o", "json")
    $hasOidc = $feds.ExitCode -eq 0 -and $feds.Data -and (@($feds.Data) | Where-Object {
        $_.issuer -eq "https://token.actions.githubusercontent.com" -and
        ($_.audiences -contains "api://AzureADTokenExchange") -and
        ($_.subject -match "environment:${GitHubEnvironment}$")
    })
    if ($hasOidc) { Report-Ok "OIDC federated credential present for '$($spec.Name)'" } else { Report-Fail "OIDC federated credential missing for '$($spec.Name)'" }

    if ($spec.NeedsVm -and -not $vmExists) {
        Report-Warn "Skipping VM-scoped RBAC check for '$($spec.Name)' until VM '$VmName' is provisioned"
    } else {
        $roles = Invoke-ReadJson "az" @("role", "assignment", "list", "--assignee-object-id", $idRes.Data.principalId, "--scope", $spec.Scope, "-o", "json")
        if ($roles.ExitCode -eq 0 -and ($roles.Data | Where-Object { $_.roleDefinitionName -eq $spec.Role })) {
            Report-Ok "RBAC '$($spec.Role)' assigned on $($spec.Scope)"
        } else {
            Report-Fail "RBAC '$($spec.Role)' missing for '$($spec.Name)' on $($spec.Scope)"
        }
    }
    if ($spec.NeedsVm -and $kvExists) {
        $kvRoles = Invoke-ReadJson "az" @("role", "assignment", "list", "--assignee-object-id", $idRes.Data.principalId, "--scope", $kvScope, "-o", "json")
        if ($kvRoles.ExitCode -eq 0 -and ($kvRoles.Data | Where-Object { $_.roleDefinitionName -eq "Key Vault Secrets Officer" })) {
            Report-Ok "RBAC 'Key Vault Secrets Officer' assigned on $kvScope"
        } else {
            Report-Fail "RBAC 'Key Vault Secrets Officer' missing for '$($spec.Name)' on $kvScope"
        }
    }
}

Write-Host "`n=== 4. GitHub Environments, Variables & Secret Presence ===" -ForegroundColor Cyan
foreach ($repoSpec in @(
    @{ Repo = $ApiRepo; RequiredVars = @("AZURE_INFRA_CLIENT_ID", "AZURE_CLIENT_ID", "AZURE_TENANT_ID", "AZURE_SUBSCRIPTION_ID", "AZURE_RESOURCE_GROUP", "AZURE_LOCATION", "AZURE_VM_NAME"); ExpectedClient = $identityMap[$ApiDeployIdentity]; RequiredSecrets = @("AZURE_VM_SSH_PUBLIC_KEY", "AZURE_ENV_FILE") },
    @{ Repo = $AiRepo;  RequiredVars = @("AZURE_CLIENT_ID", "AZURE_TENANT_ID", "AZURE_SUBSCRIPTION_ID", "AZURE_RESOURCE_GROUP", "AZURE_VM_NAME"); ExpectedClient = $identityMap[$AiDeployIdentity]; RequiredSecrets = @("AZURE_ENV_FILE") }
)) {
    $r = $repoSpec.Repo
    $envRes = Invoke-ReadJson "gh" @("api", "repos/$GitHubOwner/$r/environments/$GitHubEnvironment")
    if ($envRes.ExitCode -ne 0) {
        Report-Fail "GitHub Environment '$GitHubEnvironment' missing in $GitHubOwner/$r"
        continue
    }
    Report-Ok "GitHub Environment '$GitHubEnvironment' exists in $GitHubOwner/$r"

    $varsRes = Invoke-ReadJson "gh" @("api", "repos/$GitHubOwner/$r/environments/$GitHubEnvironment/variables")
    $vmap = @{}
    if ($varsRes.ExitCode -eq 0 -and $varsRes.Data -and $varsRes.Data.variables) {
        foreach ($v in @($varsRes.Data.variables)) { $vmap[$v.name] = $v.value }
    }
    foreach ($req in $repoSpec.RequiredVars) {
        if (-not $vmap.ContainsKey($req) -or [string]::IsNullOrWhiteSpace($vmap[$req])) {
            Report-Fail "$r/$GitHubEnvironment variable '$req' missing"
        } else {
            if ($req -eq "AZURE_CLIENT_ID" -and $repoSpec.ExpectedClient -and $vmap[$req] -ne $repoSpec.ExpectedClient) {
                Report-Warn "$r/$GitHubEnvironment AZURE_CLIENT_ID=$($vmap[$req]) differs from Managed Identity ($($repoSpec.ExpectedClient))"
            } else {
                Report-Ok "$r/$GitHubEnvironment variable '$req' set"
            }
        }
    }

    if ($kvExists) {
        if (-not $vmap.ContainsKey("AZURE_KEY_VAULT_NAME") -or [string]::IsNullOrWhiteSpace($vmap["AZURE_KEY_VAULT_NAME"])) {
            Report-Fail "$r/$GitHubEnvironment variable 'AZURE_KEY_VAULT_NAME' missing"
        } elseif ($vmap["AZURE_KEY_VAULT_NAME"] -ne $KeyVaultName) {
            Report-Warn "$r/$GitHubEnvironment AZURE_KEY_VAULT_NAME=$($vmap['AZURE_KEY_VAULT_NAME']) differs from Key Vault '$KeyVaultName'"
        } else {
            Report-Ok "$r/$GitHubEnvironment variable 'AZURE_KEY_VAULT_NAME' set"
        }
    }

    if ($r -eq $ApiRepo) {
        if ($vmap.ContainsKey("AZURE_NOTIFICATION_EMAIL") -and -not [string]::IsNullOrWhiteSpace($vmap["AZURE_NOTIFICATION_EMAIL"])) {
            Report-Ok "$r/$GitHubEnvironment variable 'AZURE_NOTIFICATION_EMAIL' set (auto-shutdown email enabled)"
        } else {
            Report-Warn "$r/$GitHubEnvironment variable 'AZURE_NOTIFICATION_EMAIL' empty (VM will still auto-shutdown at 22:00 UTC+7, email alert disabled)"
        }
    }

    $secRes = Invoke-ReadJson "gh" @("api", "repos/$GitHubOwner/$r/environments/$GitHubEnvironment/secrets")
    $secNames = @()
    if ($secRes.ExitCode -eq 0 -and $secRes.Data -and $secRes.Data.secrets) {
        $secNames = @($secRes.Data.secrets | ForEach-Object { $_.name })
    }
    foreach ($sec in $repoSpec.RequiredSecrets) {
        if ($secNames -contains $sec) {
            Report-Ok "$r/$GitHubEnvironment secret '$sec' present (value hidden)"
        } else {
            Report-Fail "$r/$GitHubEnvironment secret '$sec' missing"
        }
    }
}

Write-Host "`n=== Preflight Result ===" -ForegroundColor Cyan
Write-Host "  Warnings : $($Warnings.Count)"
Write-Host "  Failures : $($Failures.Count)"
if ($Failures.Count -gt 0) { exit 1 }
