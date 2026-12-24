#Requires -Version 5.1
<#
.SYNOPSIS
    Shared read-only Azure CLI, policy, SKU, and infrastructure-aware quota validation helpers
    used by deploy/azure/preflight.ps1 and deploy/azure/bootstrap.ps1.
#>

function Invoke-CliCaptured {
    param(
        [Parameter(Mandatory = $true)][string]$Tool,
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [string]$StdinText = "",
        [switch]$ParseJson,
        [switch]$AllowFailure
    )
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

    $stdoutLines = [System.Collections.Generic.List[string]]::new()
    $stderrLines = [System.Collections.Generic.List[string]]::new()
    foreach ($item in @($raw)) {
        if ($item -is [System.Management.Automation.ErrorRecord]) {
            $stderrLines.Add($item.ToString())
        } elseif ($null -ne $item) {
            $stdoutLines.Add($item.ToString())
        }
    }

    $stdoutText = ($stdoutLines -join "`n").Trim()
    $stderrText = ($stderrLines -join "`n").Trim()
    $errSummary = if ($stderrText) { $stderrText } elseif ($stdoutText) { $stdoutText } else { "exit code $code (no output)" }

    if ($code -ne 0 -and -not $AllowFailure) {
        throw "$Tool $($Arguments -join ' ') failed (exit $code): $errSummary"
    }

    $parsed = $null
    if ($ParseJson -and $code -eq 0 -and -not [string]::IsNullOrWhiteSpace($stdoutText)) {
        try {
            $parsed = $stdoutText | ConvertFrom-Json
        } catch {
            if (-not $AllowFailure) {
                throw "$Tool $($Arguments -join ' ') returned invalid JSON: $($_.Exception.Message)"
            }
            return [pscustomobject]@{
                ExitCode = 1
                Data     = $null
                Output   = $stdoutText
                Error    = "Invalid JSON response: $($_.Exception.Message)"
            }
        }
    }

    return [pscustomobject]@{
        ExitCode = $code
        Data     = $parsed
        Output   = if ($code -eq 0) { $stdoutText } else { $errSummary }
        Error    = if ($code -eq 0) { "" } else { $errSummary }
    }
}

function Test-AzResourceNotFound {
    param([string]$ErrorText)
    if ([string]::IsNullOrWhiteSpace($ErrorText)) { return $false }
    return ($ErrorText -match 'ResourceNotFound|ResourceGroupNotFound|ParentResourceNotFound|NotFound|could not be found|was not found')
}

function Get-AzureVmSkuMetadata {
    param(
        [Parameter(Mandatory = $true)][string]$Location,
        [Parameter(Mandatory = $true)][string]$VmSize
    )
    $res = Invoke-CliCaptured -Tool "az" -Arguments @("vm", "list-skus", "--location", $Location, "--size", $VmSize, "--all", "-o", "json") -ParseJson -AllowFailure
    if ($res.ExitCode -ne 0) {
        return [pscustomobject]@{ Status = "ERROR"; Error = $res.Error; Sku = $null; Family = $null; Vcpus = $null; Restrictions = @() }
    }
    if (-not $res.Data) {
        return [pscustomobject]@{ Status = "NOT_FOUND"; Error = "Empty SKU list"; Sku = $null; Family = $null; Vcpus = $null; Restrictions = @() }
    }
    $sku = @($res.Data) | Where-Object { $_.resourceType -eq "virtualMachines" -and $_.name -eq $VmSize } | Select-Object -First 1
    if (-not $sku) {
        return [pscustomobject]@{ Status = "NOT_FOUND"; Error = "SKU '$VmSize' not found in '$Location'"; Sku = $null; Family = $null; Vcpus = $null; Restrictions = @() }
    }
    $vcpuCap = @($sku.capabilities) | Where-Object { $_.name -eq "vCPUs" } | Select-Object -First 1
    $vcpus = if ($vcpuCap -and $vcpuCap.value) { [int]$vcpuCap.value } else { $null }
    $locRestrictions = @(@($sku.restrictions) | Where-Object { $_.type -eq "Location" -or $_.reasonCode -eq "NotAvailableForSubscription" })
    return [pscustomobject]@{
        Status       = "FOUND"
        Error        = ""
        Sku          = $sku
        Family       = $sku.family
        Vcpus        = $vcpus
        Restrictions = $locRestrictions
    }
}

function Test-AzureRegionPolicy {
    param(
        [Parameter(Mandatory = $true)][string]$SubscriptionId,
        [Parameter(Mandatory = $true)][string]$Location
    )
    $res = Invoke-CliCaptured -Tool "az" -Arguments @("policy", "assignment", "list", "--scope", "/subscriptions/$SubscriptionId", "-o", "json") -ParseJson -AllowFailure
    if ($res.ExitCode -ne 0) {
        return [pscustomobject]@{
            Status  = "UNKNOWN"
            Message = "Azure Policy region restrictions UNKNOWN (could not read policy assignments: $($res.Error))"
        }
    }

    $checkedCount = 0
    foreach ($assignment in @($res.Data)) {
        if (-not $assignment -or -not $assignment.parameters) { continue }
        $locParam = $assignment.parameters.PSObject.Properties["listOfAllowedLocations"]
        if ($locParam -and $locParam.Value -and $locParam.Value.value) {
            $checkedCount++
            $allowed = @($locParam.Value.value | ForEach-Object { $_.ToString().ToLowerInvariant() })
            if ($allowed -notcontains $Location.ToLowerInvariant()) {
                $name = if ($assignment.displayName) { $assignment.displayName } else { $assignment.name }
                return [pscustomobject]@{
                    Status  = "BLOCKED"
                    Message = "Azure Policy '$name' restricts deployments to [$($allowed -join ', ')] — '$Location' is not allowed"
                }
            }
        }
    }

    if ($checkedCount -eq 0) {
        return [pscustomobject]@{
            Status  = "UNKNOWN"
            Message = "Azure Policy region restrictions UNKNOWN (no subscription-level listOfAllowedLocations policy found; management-group policies may still apply)"
        }
    }

    return [pscustomobject]@{
        Status  = "ALLOWED"
        Message = "Azure Policy allows deployment in '$Location' ($checkedCount subscription policy assignment(s) checked)"
    }
}

function Test-AzureVmQuota {
    param(
        [Parameter(Mandatory = $true)][string]$SubscriptionId,
        [Parameter(Mandatory = $true)][string]$ResourceGroup,
        [Parameter(Mandatory = $true)][string]$Location,
        [Parameter(Mandatory = $true)][string]$VmName,
        [Parameter(Mandatory = $true)][string]$VmSize
    )

    $findings = [System.Collections.Generic.List[object]]::new()
    $addFinding = {
        param([string]$Level, [string]$Message)
        $findings.Add([pscustomobject]@{ Level = $Level; Message = $Message })
    }

    # 1. Region availability
    $locs = Invoke-CliCaptured -Tool "az" -Arguments @("account", "list-locations", "-o", "json") -ParseJson -AllowFailure
    if ($locs.ExitCode -ne 0) {
        & $addFinding "WARN" "Could not verify region '$Location' in subscription locations: $($locs.Error)"
    } elseif ($locs.Data | Where-Object { $_.name -eq $Location }) {
        & $addFinding "OK" "Region '$Location' available"
    } else {
        & $addFinding "FAIL" "Region '$Location' not available in subscription locations (no automatic fallback)"
    }

    # 2. Read-only Azure Policy check
    $pol = Test-AzureRegionPolicy -SubscriptionId $SubscriptionId -Location $Location
    switch ($pol.Status) {
        "ALLOWED" { & $addFinding "OK"   $pol.Message }
        "BLOCKED" { & $addFinding "FAIL" $pol.Message }
        default   { & $addFinding "WARN" $pol.Message }
    }

    # 3. Inspect existing VM (distinguish not-found from CLI/auth/permission errors)
    $vmExists = $false
    $vmObj = $null
    $vmRes = Invoke-CliCaptured -Tool "az" -Arguments @("vm", "show", "--resource-group", $ResourceGroup, "--name", $VmName, "--show-details", "-o", "json") -ParseJson -AllowFailure
    if ($vmRes.ExitCode -eq 0 -and $vmRes.Data) {
        $vmExists = $true
        $vmObj = $vmRes.Data
    } elseif (-not (Test-AzResourceNotFound $vmRes.Error)) {
        & $addFinding "FAIL" "Failed to query existing VM '$VmName' (not a ResourceNotFound error): $($vmRes.Error)"
        return [pscustomobject]@{ Findings = $findings; HasFailures = $true; VmExists = $false; Vm = $null }
    }

    # 4. Target SKU metadata & subscription restrictions
    $targetSku = Get-AzureVmSkuMetadata -Location $Location -VmSize $VmSize
    if ($targetSku.Status -eq "ERROR") {
        & $addFinding "FAIL" "Failed to query VM SKU metadata for '$VmSize' in '$Location': $($targetSku.Error)"
    } elseif ($targetSku.Status -eq "NOT_FOUND") {
        & $addFinding "FAIL" "VM SKU '$VmSize' not found in '$Location'"
    } else {
        if ($targetSku.Restrictions.Count -gt 0) {
            $reasons = ($targetSku.Restrictions | ForEach-Object { $_.reasonCode }) -join ", "
            & $addFinding "FAIL" "VM SKU '$VmSize' is restricted in '$Location' ($reasons)"
        } else {
            & $addFinding "OK" "VM SKU '$VmSize' unrestricted in '$Location' (family=$($targetSku.Family), vCPUs=$($targetSku.Vcpus))"
        }
    }

    # 5. Regional & family usage metadata
    $usageRes = Invoke-CliCaptured -Tool "az" -Arguments @("vm", "list-usage", "--location", $Location, "-o", "json") -ParseJson -AllowFailure
    $coresQuota = $null
    $targetFamQuota = $null
    if ($usageRes.ExitCode -ne 0) {
        & $addFinding "FAIL" "Failed to query VM quota usage in '$Location': $($usageRes.Error)"
    } elseif (-not $usageRes.Data -or @($usageRes.Data).Count -eq 0) {
        & $addFinding "WARN" "VM quota usage in '$Location' is empty/unknown (not treating as zero)"
    } else {
        $coresQuota = @($usageRes.Data) | Where-Object { $_.name.value -eq "cores" } | Select-Object -First 1
        if (-not $coresQuota) {
            & $addFinding "WARN" "Regional vCPU quota ('cores') metadata missing/unknown in '$Location'"
        }
        if ($targetSku.Family) {
            $targetFamQuota = @($usageRes.Data) | Where-Object { $_.name.value -eq $targetSku.Family } | Select-Object -First 1
            if (-not $targetFamQuota) {
                & $addFinding "WARN" "VM family quota '$($targetSku.Family)' metadata missing/unknown in '$Location'"
            }
        }
    }

    # 6. Infrastructure-aware quota evaluation (Cases A, B, C, D)
    $checkQuota = {
        param($QuotaObj, [string]$Label, [int]$AdditionalNeeded, [bool]$DeallocatedNote)
        if (-not $QuotaObj) { return }
        $used = [int]$QuotaObj.currentValue
        $limit = [int]$QuotaObj.limit
        $avail = $limit - $used
        if ($AdditionalNeeded -eq 0) {
            & $addFinding "OK" "${Label}: $used/$limit used, additional required: 0"
        } elseif ($avail -ge $AdditionalNeeded) {
            $suffix = if ($DeallocatedNote) { " (needed when starting deallocated VM)" } else { "" }
            & $addFinding "OK" "${Label}: $used/$limit used, additional required: $AdditionalNeeded$suffix"
        } else {
            $suffix = if ($DeallocatedNote) { " (deallocated VM does not hold active quota; starting it requires $AdditionalNeeded vCPUs)" } else { "" }
            & $addFinding "FAIL" "Insufficient ${Label} in '$Location': $used/$limit used ($avail available, additional required: $AdditionalNeeded)$suffix"
        }
    }

    if (-not $vmExists) {
        # CASE A: Fresh provisioning (no existing VM)
        if ($null -eq $targetSku.Vcpus) {
            & $addFinding "WARN" "Cannot evaluate quota for '$VmSize' because vCPU count is unknown"
        } else {
            & $checkQuota $coresQuota "Regional quota" $targetSku.Vcpus $false
            if ($targetSku.Family) {
                & $checkQuota $targetFamQuota "VM family quota ($($targetSku.Family))" $targetSku.Vcpus $false
            }
        }
    } else {
        $existingLoc = if ($vmObj.location) { $vmObj.location.ToString().ToLowerInvariant() } else { "" }
        $existingSkuName = if ($vmObj.hardwareProfile) { $vmObj.hardwareProfile.vmSize } else { "" }
        $powerState = if ($vmObj.PSObject.Properties["powerState"] -and $vmObj.powerState) { $vmObj.powerState.ToString() } else { "unknown" }
        $isDeallocated = ($powerState -match 'deallocated')

        if ($existingLoc -and $existingLoc -ne $Location.ToLowerInvariant()) {
            # CASE D: Existing VM is in a different region
            & $addFinding "FAIL" "Configuration drift: existing VM '$VmName' is in '$existingLoc', but target AZURE_LOCATION is '$Location'. Do not automatically recreate or relocate the VM."
        } elseif ($existingSkuName -eq $VmSize) {
            # CASE B: Existing VM matches region and SKU
            & $addFinding "OK" "Existing VM '$VmName' matches '$VmSize' in '$Location' (powerState: $powerState)"
            if ($isDeallocated) {
                if ($null -eq $targetSku.Vcpus) {
                    & $addFinding "WARN" "Existing VM '$VmName' is deallocated and target vCPU count is unknown; cannot verify startup quota"
                } else {
                    & $addFinding "WARN" "Existing VM '$VmName' is deallocated (active usage does not include its $($targetSku.Vcpus) vCPUs); verifying startup capacity"
                    & $checkQuota $coresQuota "Regional quota" $targetSku.Vcpus $true
                    if ($targetSku.Family) {
                        & $checkQuota $targetFamQuota "VM family quota ($($targetSku.Family))" $targetSku.Vcpus $true
                    }
                }
            } else {
                & $checkQuota $coresQuota "Regional quota" 0 $false
                if ($targetSku.Family) {
                    & $checkQuota $targetFamQuota "VM family quota ($($targetSku.Family))" 0 $false
                }
            }
        } else {
            # CASE C: Existing VM is being resized
            & $addFinding "WARN" "Existing VM '$VmName' resize detected: '$existingSkuName' -> '$VmSize' (powerState: $powerState)"
            $currentSku = Get-AzureVmSkuMetadata -Location $Location -VmSize $existingSkuName
            if ($currentSku.Status -ne "FOUND" -or $null -eq $currentSku.Vcpus -or $null -eq $targetSku.Vcpus) {
                & $addFinding "WARN" "Cannot determine exact incremental resize quota (current SKU '$existingSkuName' or target SKU '$VmSize' metadata unknown)"
            } elseif ($isDeallocated) {
                & $addFinding "WARN" "Existing VM '$VmName' is deallocated; full target capacity ($($targetSku.Vcpus) vCPUs) will be required on start"
                & $checkQuota $coresQuota "Regional quota" $targetSku.Vcpus $true
                if ($targetSku.Family) {
                    & $checkQuota $targetFamQuota "VM family quota ($($targetSku.Family))" $targetSku.Vcpus $true
                }
            } else {
                $addRegional = [Math]::Max(0, $targetSku.Vcpus - $currentSku.Vcpus)
                if ($currentSku.Family -eq $targetSku.Family) {
                    $addFamily = $addRegional
                } else {
                    # Cross-family resize requires full target family quota
                    $addFamily = $targetSku.Vcpus
                }
                & $checkQuota $coresQuota "Regional quota" $addRegional $false
                if ($targetSku.Family) {
                    & $checkQuota $targetFamQuota "VM family quota ($($targetSku.Family))" $addFamily $false
                }
            }
        }
    }

    $hasFailures = (@($findings | Where-Object { $_.Level -eq "FAIL" }).Count -gt 0)
    return [pscustomobject]@{
        Findings    = $findings
        HasFailures = $hasFailures
        VmExists    = $vmExists
        Vm          = $vmObj
    }
}
