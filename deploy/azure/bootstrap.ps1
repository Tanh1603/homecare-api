<#
.SYNOPSIS
    Idempotent Azure OIDC & GitHub Environment bootstrap for HomeCare (homecare-api / homecare-ai-agent).
.DESCRIPTION
    - Reuses existing Resource Group and GitHub Environment (preserves protection rules & secrets).
    - Checks existing deployment branch policies and GitHub Environment variables before mutating.
    - Detects configuration drift and requires explicit -Force to overwrite conflicting values.
    - Retains User Assigned Managed Identity architecture; detects existing manual App Registrations
      without modifying or deleting them, and warns if AZURE_CLIENT_ID references another identity.
    - Supports both legacy (`repo:<owner>/<repo>:environment:<env>`) and immutable OIDC subject formats;
      verifies existing federated credentials by issuer, subject, and audience to avoid duplicates.
    - Separates infrastructure permissions (`infra`: RG-scoped Contributor) from application deployment
      permissions (`api-deploy` / `ai-deploy`: VM-scoped Virtual Machine Contributor).
    - Checks native CLI exit codes after every `az` and `gh` command.
    - Supports `-WhatIf` (zero mutations) and outputs Created/Reused/Updated/Skipped/Failed summary.
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [ValidateSet("infra", "api-deploy", "ai-deploy")]
    [string]$RoleScope = "infra",
    [string]$ResourceGroup = "rg-homecare-dev",
    [string]$Location = "taiwannorth",
    [string]$VmName = "vm-homecare-dev",
    [string]$VmSize = "Standard_B4as_v2",
    [string]$KeyVaultName = "",
    [string]$NotificationEmail = "",
    [string]$IdentityName = "",
    [string]$GitHubOwner = "Tanh1603",
    [string]$GitHubRepo = "",
    [string]$GitHubEnvironment = "azure-dev",
    [string]$AllowedBranch = "main",
    [switch]$UseImmutableOidc,
    [switch]$Force
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if (-not $GitHubRepo) {
    $GitHubRepo = if ($RoleScope -eq "ai-deploy") { "homecare-ai-agent" } else { "homecare-api" }
}
if (-not $IdentityName) {
    $IdentityName = switch ($RoleScope) {
        "infra"      { "id-homecare-infra-dev" }
        "api-deploy" { "id-homecare-api-deploy-dev" }
        "ai-deploy"  { "id-homecare-ai-deploy-dev" }
    }
}

$Summary = [ordered]@{
    Created = [System.Collections.Generic.List[string]]::new()
    Reused  = [System.Collections.Generic.List[string]]::new()
    Updated = [System.Collections.Generic.List[string]]::new()
    Skipped = [System.Collections.Generic.List[string]]::new()
    Failed  = [System.Collections.Generic.List[string]]::new()
}

function Add-Result([string]$Bucket, [string]$Item) {
    $Summary[$Bucket].Add($Item)
    $color = switch ($Bucket) {
        "Created" { "Green" }
        "Updated" { "Yellow" }
        "Reused"  { "Cyan" }
        "Skipped" { "DarkYellow" }
        "Failed"  { "Red" }
    }
    Write-Host "  [$Bucket] $Item" -ForegroundColor $color
}

function Require-Cli([string]$Name) {
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) {
        throw "Required CLI '$Name' is not installed or not in PATH."
    }
}

function Invoke-Cli([string]$Tool, [string[]]$Arguments, [string]$StdinText = "", [switch]$AllowFailure) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        if ($StdinText -ne "") {
            $raw = $StdinText | & $Tool @Arguments 2>&1
        } else {
            $raw = & $Tool @Arguments 2>&1
        }
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    $text = ($raw | Out-String).Trim()
    if ($code -ne 0 -and -not $AllowFailure) {
        throw "$Tool $($Arguments -join ' ') failed (exit $code): $text"
    }
    return [pscustomobject]@{ ExitCode = $code; Output = $text }
}

function Invoke-CliJson([string]$Tool, [string[]]$Arguments, [switch]$AllowFailure) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $stdout = & $Tool @Arguments 2>$null
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    $text = ($stdout | Where-Object { $_ -isnot [System.Management.Automation.ErrorRecord] } | Out-String).Trim()
    if ($code -ne 0 -and -not $AllowFailure) {
        throw "$Tool $($Arguments -join ' ') failed (exit $code): $text"
    }
    if ($code -ne 0 -or [string]::IsNullOrWhiteSpace($text)) {
        return [pscustomobject]@{ ExitCode = $code; Data = $null; Output = $text }
    }
    return [pscustomobject]@{ ExitCode = 0; Data = ($text | ConvertFrom-Json); Output = $text }
}

Require-Cli "az"
Require-Cli "gh"

Write-Host "=== 1. Checking Azure CLI & GitHub CLI sessions (scope=$RoleScope, repo=$GitHubOwner/$GitHubRepo) ===" -ForegroundColor Cyan
$acctRes = Invoke-CliJson "az" @("account", "show", "-o", "json")
$account = $acctRes.Data
$subId = $account.id
$tenantId = $account.tenantId
Write-Host "  Subscription : $($account.name) ($subId)"
Write-Host "  Tenant       : $tenantId"

$ghAuth = Invoke-Cli "gh" @("auth", "status") -AllowFailure
if ($ghAuth.ExitCode -ne 0) {
    throw "GitHub CLI is not authenticated. Run 'gh auth login' first."
}

Write-Host "`n=== 2. Checking region availability, SKU restrictions & VM quota ($Location / $VmSize) ===" -ForegroundColor Cyan
$locRes = Invoke-CliJson "az" @("account", "list-locations", "-o", "json") -AllowFailure
if ($locRes.ExitCode -eq 0 -and $locRes.Data) {
    if (-not ($locRes.Data | Where-Object { $_.name -eq $Location })) {
        Write-Warning "Region '$Location' was not listed in allowed account locations (manual fallback option: eastasia; no automatic fallback performed)."
    }
}

$vmFamily = $null
$requiredVcpus = 4
$skuRes = Invoke-CliJson "az" @("vm", "list-skus", "--location", $Location, "--size", $VmSize, "--all", "-o", "json") -AllowFailure
if ($skuRes.ExitCode -eq 0 -and $skuRes.Data) {
    $sku = @($skuRes.Data) | Where-Object { $_.resourceType -eq "virtualMachines" -and $_.name -eq $VmSize } | Select-Object -First 1
    if (-not $sku) {
        Write-Warning "VM SKU '$VmSize' not found in '$Location' (manual fallback option: eastasia)."
    } else {
        $vmFamily = $sku.family
        $vcpuCap = @($sku.capabilities) | Where-Object { $_.name -eq "vCPUs" } | Select-Object -First 1
        if ($vcpuCap -and $vcpuCap.value) { $requiredVcpus = [int]$vcpuCap.value }
        $locRestrictions = @(@($sku.restrictions) | Where-Object { $_.type -eq "Location" -or $_.reasonCode -eq "NotAvailableForSubscription" })
        if ($locRestrictions.Count -gt 0) {
            $reasons = ($locRestrictions | ForEach-Object { $_.reasonCode }) -join ", "
            Write-Warning "VM SKU '$VmSize' is RESTRICTED in '$Location' ($reasons). Re-run explicitly with -Location eastasia if needed (no automatic fallback)."
        } else {
            Write-Host "  SKU '$VmSize' available in '$Location' (family=$vmFamily, vCPUs=$requiredVcpus)."
        }
    }
} else {
    Write-Warning "Could not query VM SKU metadata for '$VmSize' in '$Location' (quota family unknown)."
}

$usageRes = Invoke-CliJson "az" @("vm", "list-usage", "--location", $Location, "-o", "json") -AllowFailure
if ($usageRes.ExitCode -eq 0 -and $usageRes.Data) {
    $coresQuota = @($usageRes.Data) | Where-Object { $_.name.value -eq "cores" } | Select-Object -First 1
    if ($coresQuota) {
        $availCores = [int]$coresQuota.limit - [int]$coresQuota.currentValue
        Write-Host "  Quota $($coresQuota.name.localizedValue): $($coresQuota.currentValue) / $($coresQuota.limit) (available=$availCores, need=$requiredVcpus)"
        if ($availCores -lt $requiredVcpus) {
            Write-Warning "Insufficient regional vCPU quota in '$Location' ($availCores available, need $requiredVcpus)."
        }
    } else {
        Write-Warning "Regional vCPU quota ('cores') is unknown/unavailable in '$Location'."
    }
    if ($vmFamily) {
        $famQuota = @($usageRes.Data) | Where-Object { $_.name.value -eq $vmFamily } | Select-Object -First 1
        if ($famQuota) {
            $availFam = [int]$famQuota.limit - [int]$famQuota.currentValue
            Write-Host "  Quota $($famQuota.name.localizedValue) ($vmFamily): $($famQuota.currentValue) / $($famQuota.limit) (available=$availFam, need=$requiredVcpus)"
            if ($availFam -lt $requiredVcpus) {
                Write-Warning "Insufficient VM family quota '$vmFamily' in '$Location' ($availFam available, need $requiredVcpus)."
            }
        } else {
            Write-Warning "VM family quota for '$vmFamily' is unknown/unavailable in '$Location'."
        }
    }
} else {
    Write-Warning "VM quota usage in '$Location' is unavailable/could not be queried."
}

Write-Host "`n=== 3. Checking existing manual App Registrations (read-only) ===" -ForegroundColor Cyan
$appsRes = Invoke-CliJson "az" @("ad", "app", "list", "--filter", "startswith(displayName,'homecare')", "-o", "json") -AllowFailure
if ($appsRes.ExitCode -eq 0 -and $appsRes.Data -and @($appsRes.Data).Count -gt 0) {
    foreach ($app in @($appsRes.Data)) {
        Write-Warning "Detected existing App Registration '$($app.displayName)' (appId=$($app.appId)). Preserving untouched; this bootstrap uses User Assigned Managed Identity."
    }
} else {
    Write-Host "  No conflicting 'homecare*' App Registrations detected (or insufficient Entra read permission)."
}

Write-Host "`n=== 4. Resource Group '$ResourceGroup' ===" -ForegroundColor Cyan
$rgShow = Invoke-CliJson "az" @("group", "show", "--name", $ResourceGroup, "-o", "json") -AllowFailure
if ($rgShow.ExitCode -eq 0 -and $rgShow.Data) {
    $rgLoc = $rgShow.Data.location
    if ($rgLoc -and $rgLoc -ne $Location) {
        Add-Result "Reused" "ResourceGroup:$ResourceGroup (metadata location='$rgLoc'; target deployment region='$Location')"
    } else {
        Add-Result "Reused" "ResourceGroup:$ResourceGroup"
    }
} else {
    if ($PSCmdlet.ShouldProcess($ResourceGroup, "Create Azure Resource Group in $Location")) {
        Invoke-Cli "az" @("group", "create", "--name", $ResourceGroup, "--location", $Location, "--tags", "project=homecare", "environment=dev", "-o", "none") | Out-Null
        Add-Result "Created" "ResourceGroup:$ResourceGroup"
    } else {
        Add-Result "Skipped" "ResourceGroup:$ResourceGroup (WhatIf)"
    }
}

Write-Host "`n=== 5. User Assigned Managed Identity '$IdentityName' ===" -ForegroundColor Cyan
$idRes = Invoke-CliJson "az" @("identity", "show", "--resource-group", $ResourceGroup, "--name", $IdentityName, "-o", "json") -AllowFailure
$identity = $idRes.Data
if ($identity) {
    Add-Result "Reused" "ManagedIdentity:$IdentityName"
} else {
    if ($PSCmdlet.ShouldProcess($IdentityName, "Create User Assigned Managed Identity in $ResourceGroup")) {
        $createId = Invoke-CliJson "az" @("identity", "create", "--resource-group", $ResourceGroup, "--name", $IdentityName, "--location", $Location, "-o", "json") -AllowFailure
        if ($createId.ExitCode -eq 0) {
            $identity = $createId.Data
            Add-Result "Created" "ManagedIdentity:$IdentityName"
        } else {
            Add-Result "Failed" "ManagedIdentity:$IdentityName ($($createId.Output))"
            throw "Failed creating Managed Identity '$IdentityName'."
        }
    } else {
        Add-Result "Skipped" "ManagedIdentity:$IdentityName (WhatIf)"
    }
}

$clientId = if ($identity) { $identity.clientId } else { "<pending-whatif>" }
$principalId = if ($identity) { $identity.principalId } else { "<pending-whatif>" }

Write-Host "`n=== 6. OIDC Federated Identity Credential ===" -ForegroundColor Cyan
$issuer = "https://token.actions.githubusercontent.com"
$audience = "api://AzureADTokenExchange"
$subject = "repo:${GitHubOwner}/${GitHubRepo}:environment:${GitHubEnvironment}"

if ($UseImmutableOidc) {
    $repoMeta = Invoke-CliJson "gh" @("api", "repos/$GitHubOwner/$GitHubRepo") -AllowFailure
    if ($repoMeta.ExitCode -eq 0 -and $repoMeta.Data -and $repoMeta.Data.id -and $repoMeta.Data.owner -and $repoMeta.Data.owner.id) {
        $ownerLogin = if ($repoMeta.Data.owner.login) { $repoMeta.Data.owner.login } else { $GitHubOwner }
        $repoName = if ($repoMeta.Data.name) { $repoMeta.Data.name } else { $GitHubRepo }
        $ownerId = $repoMeta.Data.owner.id
        $repoId = $repoMeta.Data.id
        # GitHub Actions immutable OIDC subject format: repo:<owner>@<owner_id>/<repo>@<repo_id>:environment:<env>
        $subject = "repo:${ownerLogin}@${ownerId}/${repoName}@${repoId}:environment:${GitHubEnvironment}"
        Write-Host "  Using immutable OIDC subject: $subject"
    } else {
        Write-Warning "Could not query GitHub repo/owner numeric IDs; falling back to legacy OIDC subject."
    }
}

$fedName = "github-$GitHubRepo-$GitHubEnvironment-$RoleScope"
if ($identity) {
    $fedsRes = Invoke-CliJson "az" @("identity", "federated-credential", "list", "--identity-name", $IdentityName, "--resource-group", $ResourceGroup, "-o", "json") -AllowFailure
    $existingMatch = $null
    if ($fedsRes.ExitCode -eq 0 -and $fedsRes.Data) {
        $existingMatch = @($fedsRes.Data) | Where-Object {
            $_.issuer -eq $issuer -and $_.subject -eq $subject -and ($_.audiences -contains $audience)
        } | Select-Object -First 1
    }
    if ($existingMatch) {
        Add-Result "Reused" "FederatedCredential:$($existingMatch.name) (matched issuer/subject/audience)"
    } else {
        if ($PSCmdlet.ShouldProcess($fedName, "Create OIDC federated credential for $subject")) {
            Invoke-Cli "az" @(
                "identity", "federated-credential", "create",
                "--name", $fedName,
                "--identity-name", $IdentityName,
                "--resource-group", $ResourceGroup,
                "--issuer", $issuer,
                "--subject", $subject,
                "--audience", $audience,
                "-o", "none"
            ) | Out-Null
            Add-Result "Created" "FederatedCredential:$fedName"
        } else {
            Add-Result "Skipped" "FederatedCredential:$fedName (WhatIf)"
        }
    }
} else {
    Add-Result "Skipped" "FederatedCredential:$fedName (Identity not yet created)"
}

Write-Host "`n=== 7. Least-Privilege RBAC Role Assignment (scope=$RoleScope) ===" -ForegroundColor Cyan
$rgScope = "/subscriptions/$subId/resourceGroups/$ResourceGroup"
$vmScope = "$rgScope/providers/Microsoft.Compute/virtualMachines/$VmName"

if ($RoleScope -eq "infra") {
    $targetScope = $rgScope
    $roleName = "Contributor"
} else {
    # Application deploy identities (api-deploy / ai-deploy) are restricted to the target VM only!
    $targetScope = $vmScope
    $roleName = "Virtual Machine Contributor"
}

$scopeReady = $true
if ($RoleScope -ne "infra") {
    $vmCheck = Invoke-CliJson "az" @("vm", "show", "--resource-group", $ResourceGroup, "--name", $VmName, "-o", "json") -AllowFailure
    if ($vmCheck.ExitCode -ne 0) {
        $scopeReady = $false
        Add-Result "Skipped" "RoleAssignment:$roleName on $VmName (VM not provisioned yet; re-run after Bicep apply)"
    }
}

if ($scopeReady -and $identity) {
    $rolesRes = Invoke-CliJson "az" @("role", "assignment", "list", "--assignee-object-id", $principalId, "--scope", $targetScope, "-o", "json") -AllowFailure
    $hasRole = ($rolesRes.ExitCode -eq 0 -and $rolesRes.Data -and (@($rolesRes.Data) | Where-Object { $_.roleDefinitionName -eq $roleName }))
    if ($hasRole) {
        Add-Result "Reused" "RoleAssignment:$roleName on $targetScope"
    } else {
        if ($PSCmdlet.ShouldProcess($targetScope, "Assign '$roleName' to '$IdentityName'")) {
            $assignRes = Invoke-Cli "az" @(
                "role", "assignment", "create",
                "--assignee-object-id", $principalId,
                "--assignee-principal-type", "ServicePrincipal",
                "--role", $roleName,
                "--scope", $targetScope,
                "-o", "none"
            ) -AllowFailure
            if ($assignRes.ExitCode -eq 0) {
                Add-Result "Created" "RoleAssignment:$roleName on $targetScope"
            } else {
                Add-Result "Failed" "RoleAssignment:$roleName ($($assignRes.Output))"
                Write-Warning "Manual step: Azure Portal -> IAM on '$targetScope' -> Assign '$roleName' to Managed Identity '$IdentityName'."
            }
        } else {
            Add-Result "Skipped" "RoleAssignment:$roleName on $targetScope (WhatIf)"
        }
    }
}

# Key Vault discovery & Key Vault Secrets Officer RBAC for application deploy identities
if (-not $KeyVaultName) {
    $kvList = Invoke-CliJson "az" @("keyvault", "list", "--resource-group", $ResourceGroup, "-o", "json") -AllowFailure
    if ($kvList.ExitCode -eq 0 -and $kvList.Data -and @($kvList.Data).Count -gt 0) {
        $KeyVaultName = @($kvList.Data)[0].name
    }
}

if ($RoleScope -ne "infra" -and $identity) {
    if (-not $KeyVaultName) {
        Add-Result "Skipped" "RoleAssignment:Key Vault Secrets Officer (Key Vault not provisioned yet; re-run after Bicep apply)"
    } else {
        $kvScope = "$rgScope/providers/Microsoft.KeyVault/vaults/$KeyVaultName"
        $kvRole = "Key Vault Secrets Officer"
        $kvRolesRes = Invoke-CliJson "az" @("role", "assignment", "list", "--assignee-object-id", $principalId, "--scope", $kvScope, "-o", "json") -AllowFailure
        $hasKvRole = ($kvRolesRes.ExitCode -eq 0 -and $kvRolesRes.Data -and (@($kvRolesRes.Data) | Where-Object { $_.roleDefinitionName -eq $kvRole }))
        if ($hasKvRole) {
            Add-Result "Reused" "RoleAssignment:$kvRole on $kvScope"
        } else {
            if ($PSCmdlet.ShouldProcess($kvScope, "Assign '$kvRole' to '$IdentityName'")) {
                $kvAssign = Invoke-Cli "az" @(
                    "role", "assignment", "create",
                    "--assignee-object-id", $principalId,
                    "--assignee-principal-type", "ServicePrincipal",
                    "--role", $kvRole,
                    "--scope", $kvScope,
                    "-o", "none"
                ) -AllowFailure
                if ($kvAssign.ExitCode -eq 0) {
                    Add-Result "Created" "RoleAssignment:$kvRole on $kvScope"
                } else {
                    Add-Result "Failed" "RoleAssignment:$kvRole ($($kvAssign.Output))"
                }
            } else {
                Add-Result "Skipped" "RoleAssignment:$kvRole on $kvScope (WhatIf)"
            }
        }
    }
}

# Grant VM System-Assigned Managed Identity read access (Key Vault Secrets User) on Key Vault
# Done here instead of main.bicep so the infra OIDC identity only needs Contributor (never Owner).
if ($KeyVaultName) {
    $vmInfo = Invoke-CliJson "az" @("vm", "show", "--resource-group", $ResourceGroup, "--name", $VmName, "-o", "json") -AllowFailure
    $vmPrincipalId = if ($vmInfo.ExitCode -eq 0 -and $vmInfo.Data -and $vmInfo.Data.identity) { $vmInfo.Data.identity.principalId } else { $null }
    if ($vmPrincipalId) {
        $kvScope = "$rgScope/providers/Microsoft.KeyVault/vaults/$KeyVaultName"
        $vmKvRole = "Key Vault Secrets User"
        $vmKvRolesRes = Invoke-CliJson "az" @("role", "assignment", "list", "--assignee-object-id", $vmPrincipalId, "--scope", $kvScope, "-o", "json") -AllowFailure
        $hasVmKvRole = ($vmKvRolesRes.ExitCode -eq 0 -and $vmKvRolesRes.Data -and (@($vmKvRolesRes.Data) | Where-Object { $_.roleDefinitionName -eq $vmKvRole }))
        if ($hasVmKvRole) {
            Add-Result "Reused" "RoleAssignment:$vmKvRole for VM '$VmName' on $kvScope"
        } else {
            if ($PSCmdlet.ShouldProcess($kvScope, "Assign '$vmKvRole' to VM '$VmName' Managed Identity")) {
                $vmKvAssign = Invoke-Cli "az" @(
                    "role", "assignment", "create",
                    "--assignee-object-id", $vmPrincipalId,
                    "--assignee-principal-type", "ServicePrincipal",
                    "--role", $vmKvRole,
                    "--scope", $kvScope,
                    "-o", "none"
                ) -AllowFailure
                if ($vmKvAssign.ExitCode -eq 0) {
                    Add-Result "Created" "RoleAssignment:$vmKvRole for VM '$VmName' on $kvScope"
                } else {
                    Add-Result "Failed" "RoleAssignment:$vmKvRole for VM '$VmName' ($($vmKvAssign.Output))"
                }
            } else {
                Add-Result "Skipped" "RoleAssignment:$vmKvRole for VM '$VmName' on $kvScope (WhatIf)"
            }
        }
    }
}

Write-Host "`n=== 8. GitHub Environment '$GitHubEnvironment' (preserve protection rules & secrets) ===" -ForegroundColor Cyan
$envCheck = Invoke-CliJson "gh" @("api", "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment") -AllowFailure
$envExists = ($envCheck.ExitCode -eq 0 -and $null -ne $envCheck.Data)

if ($envExists) {
    Add-Result "Reused" "GitHubEnvironment:$GitHubOwner/$GitHubRepo/$GitHubEnvironment (protection rules & secrets preserved)"
} else {
    if ($PSCmdlet.ShouldProcess("$GitHubOwner/$GitHubRepo/$GitHubEnvironment", "Create GitHub Environment")) {
        $payload = @{
            deployment_branch_policy = @{
                protected_branches     = $false
                custom_branch_policies = $true
            }
        } | ConvertTo-Json -Compress
        Invoke-Cli "gh" @("api", "--method", "PUT", "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment", "--input", "-") -StdinText $payload | Out-Null
        Add-Result "Created" "GitHubEnvironment:$GitHubOwner/$GitHubRepo/$GitHubEnvironment"
        $envExists = $true
    } else {
        Add-Result "Skipped" "GitHubEnvironment:$GitHubOwner/$GitHubRepo/$GitHubEnvironment (WhatIf)"
    }
}

# Check existing deployment branch policies before creating
if ($envExists) {
    $polRes = Invoke-CliJson "gh" @("api", "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment/deployment-branch-policies") -AllowFailure
    $existingPol = $null
    if ($polRes.ExitCode -eq 0 -and $polRes.Data -and $polRes.Data.branch_policies) {
        $existingPol = @($polRes.Data.branch_policies) | Where-Object { $_.name -eq $AllowedBranch } | Select-Object -First 1
    }
    if ($existingPol) {
        Add-Result "Reused" "BranchPolicy:$AllowedBranch on $GitHubEnvironment"
    } elseif ($polRes.ExitCode -eq 0) {
        if ($PSCmdlet.ShouldProcess("$GitHubEnvironment/$AllowedBranch", "Add deployment branch policy")) {
            $bp = @{ name = $AllowedBranch; type = "branch" } | ConvertTo-Json -Compress
            Invoke-Cli "gh" @("api", "--method", "POST", "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment/deployment-branch-policies", "--input", "-") -StdinText $bp | Out-Null
            Add-Result "Created" "BranchPolicy:$AllowedBranch on $GitHubEnvironment"
        } else {
            Add-Result "Skipped" "BranchPolicy:$AllowedBranch (WhatIf)"
        }
    } else {
        Add-Result "Skipped" "BranchPolicy:$AllowedBranch (custom_branch_policies not enabled on existing env — preserved)"
    }
}

Write-Host "`n=== 9. GitHub Environment Variables (drift detection; requires -Force to overwrite) ===" -ForegroundColor Cyan
$desiredVars = [ordered]@{
    AZURE_TENANT_ID       = $tenantId
    AZURE_SUBSCRIPTION_ID = $subId
    AZURE_RESOURCE_GROUP  = $ResourceGroup
    AZURE_VM_NAME         = $VmName
    AZURE_LOCATION        = $Location
}
if ($RoleScope -eq "infra") {
    $desiredVars["AZURE_INFRA_CLIENT_ID"] = $clientId
    if ($NotificationEmail) {
        $desiredVars["AZURE_NOTIFICATION_EMAIL"] = $NotificationEmail
    }
} else {
    $desiredVars["AZURE_CLIENT_ID"] = $clientId
}
if ($KeyVaultName) {
    $desiredVars["AZURE_KEY_VAULT_NAME"] = $KeyVaultName
}

if ($envExists) {
    $varsRes = Invoke-CliJson "gh" @("api", "repos/$GitHubOwner/$GitHubRepo/environments/$GitHubEnvironment/variables") -AllowFailure
    $existingMap = @{}
    if ($varsRes.ExitCode -eq 0 -and $varsRes.Data -and $varsRes.Data.variables) {
        foreach ($v in @($varsRes.Data.variables)) {
            $existingMap[$v.name] = $v.value
        }
    }

    foreach ($kv in $desiredVars.GetEnumerator()) {
        $name = $kv.Key
        $desired = $kv.Value
        if ($existingMap.ContainsKey($name)) {
            $current = $existingMap[$name]
            if ($current -eq $desired) {
                Add-Result "Reused" "GitHubVar:$name"
            } else {
                if ($name -match "CLIENT_ID") {
                    Write-Warning "DRIFT: GitHub variable '$name' currently points to '$current' (possibly a manual App Registration or another identity), expected '$desired' ($IdentityName)."
                } else {
                    Write-Warning "DRIFT: GitHub variable '$name' is '$current', expected '$desired'."
                }
                if ($Force) {
                    if ($PSCmdlet.ShouldProcess("$GitHubEnvironment/$name", "Overwrite conflicting GitHub variable (-Force)")) {
                        Invoke-Cli "gh" @("variable", "set", $name, "--env", $GitHubEnvironment, "--repo", "$GitHubOwner/$GitHubRepo", "--body", $desired) | Out-Null
                        Add-Result "Updated" "GitHubVar:$name (-Force)"
                    } else {
                        Add-Result "Skipped" "GitHubVar:$name (WhatIf)"
                    }
                } else {
                    Add-Result "Skipped" "GitHubVar:$name (drift detected — re-run with -Force to overwrite)"
                }
            }
        } else {
            if ($PSCmdlet.ShouldProcess("$GitHubEnvironment/$name", "Create GitHub Environment variable")) {
                Invoke-Cli "gh" @("variable", "set", $name, "--env", $GitHubEnvironment, "--repo", "$GitHubOwner/$GitHubRepo", "--body", $desired) | Out-Null
                Add-Result "Created" "GitHubVar:$name"
            } else {
                Add-Result "Skipped" "GitHubVar:$name (WhatIf)"
            }
        }
    }
}

Write-Host "`n=== Bootstrap Summary ===" -ForegroundColor Cyan
foreach ($bucket in @("Created", "Reused", "Updated", "Skipped", "Failed")) {
    Write-Host ("  {0,-8}: {1}" -f $bucket, $Summary[$bucket].Count)
}
if ($Summary.Failed.Count -gt 0) {
    exit 1
}
