#Requires -Version 5.1
<#
.SYNOPSIS
    Regression test suite for Bug #2 (infrastructure-aware VM quota validation,
    Azure Policy check, and CLI error handling) in deploy/azure/quota-helper.ps1.
    Covers all 11 required scenarios using a stateful local mock of `az`.
#>

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$AzureDir = Split-Path -Parent $PSScriptRoot
. (Join-Path $AzureDir "quota-helper.ps1")

$TempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("homecare-quota-test-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$MockBin = Join-Path $TempRoot "bin"
$StateFile = Join-Path $TempRoot "state.json"
New-Item -ItemType Directory -Path $MockBin -Force | Out-Null

$MockPy = Join-Path $MockBin "mock_az.py"
@'
import json, os, sys

with open(os.environ["MOCK_QUOTA_STATE"], "r", encoding="utf-8-sig") as f:
    st = json.load(f)

args = sys.argv[1:]

def ok(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.exit(0)

def fail(msg, code=1):
    sys.stderr.write(msg + "\n")
    sys.exit(code)

if args[:2] == ["account", "list-locations"]:
    ok([{"name": "eastasia"}, {"name": "southeastasia"}, {"name": "taiwannorth"}])

if args[:3] == ["policy", "assignment", "list"]:
    if st.get("policy_error"):
        fail(st["policy_error"], 1)
    ok(st.get("policies", []))

if args[:2] == ["vm", "show"]:
    if st.get("vm_show_error"):
        fail(st["vm_show_error"], 1)
    if st.get("vm"):
        ok(st["vm"])
    fail("(ResourceNotFound) The Resource 'Microsoft.Compute/virtualMachines/vm-homecare-dev' under resource group 'rg-homecare-dev' was not found.", 3)

if args[:2] == ["vm", "list-skus"]:
    if st.get("sku_error"):
        fail(st["sku_error"], 1)
    size = args[args.index("--size") + 1]
    skus = st.get("skus_by_size", {})
    if size in skus:
        ok([skus[size]])
    ok([])

if args[:2] == ["vm", "list-usage"]:
    if st.get("usage_error"):
        fail(st["usage_error"], 1)
    ok(st.get("usage", []))

fail(f"Unhandled az args: {args}", 2)
'@ | Set-Content -Path $MockPy -Encoding UTF8

$IsWin = ($env:OS -eq "Windows_NT")
$PathSep = [System.IO.Path]::PathSeparator
if ($IsWin) {
@"
@echo off
python "%~dp0mock_az.py" %*
"@ | Set-Content -Path (Join-Path $MockBin "az.cmd") -Encoding ASCII
} else {
    $shAz = Join-Path $MockBin "az"
    "#!/usr/bin/env sh`nexec python3 `"`$(dirname `"`$0`")/mock_az.py`" `"`$@`"`n" | Set-Content -Path $shAz -Encoding UTF8 -NoNewline
    & chmod +x $shAz
}

$DefaultSkus = @{
    "Standard_B2as_v2" = @{ resourceType = "virtualMachines"; name = "Standard_B2as_v2"; family = "standardBasv2Family"; capabilities = @(@{ name = "vCPUs"; value = "2" }); restrictions = @() }
    "Standard_B4as_v2" = @{ resourceType = "virtualMachines"; name = "Standard_B4as_v2"; family = "standardBasv2Family"; capabilities = @(@{ name = "vCPUs"; value = "4" }); restrictions = @() }
    "Standard_B8as_v2" = @{ resourceType = "virtualMachines"; name = "Standard_B8as_v2"; family = "standardBasv2Family"; capabilities = @(@{ name = "vCPUs"; value = "8" }); restrictions = @() }
    "Standard_D4s_v5"  = @{ resourceType = "virtualMachines"; name = "Standard_D4s_v5";  family = "standardDSv5Family";  capabilities = @(@{ name = "vCPUs"; value = "4" }); restrictions = @() }
}

function Set-Case([hashtable]$Overrides) {
    $base = @{
        policies     = @()
        vm           = $null
        skus_by_size = $DefaultSkus
        usage        = @(
            @{ name = @{ value = "cores"; localizedValue = "Total Regional vCPUs" }; currentValue = 4; limit = 6 },
            @{ name = @{ value = "standardBasv2Family"; localizedValue = "Standard Basv2 Family vCPUs" }; currentValue = 4; limit = 10 },
            @{ name = @{ value = "standardDSv5Family"; localizedValue = "Standard DSv5 Family vCPUs" }; currentValue = 0; limit = 2 }
        )
    }
    foreach ($k in $Overrides.Keys) { $base[$k] = $Overrides[$k] }
    $base | ConvertTo-Json -Depth 10 | Set-Content -Path $StateFile -Encoding UTF8
}

function Assert-True([bool]$Cond, [string]$Msg) {
    if (-not $Cond) { throw "ASSERTION FAILED: $Msg" }
}

$origPath = $env:PATH
$env:PATH = "$MockBin$PathSep$origPath"
$env:MOCK_QUOTA_STATE = $StateFile

try {
    # 1. Fresh subscription without VM (4/6 used -> only 2 available, need 4 -> FAIL)
    Set-Case @{ vm = $null }
    $r1 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    Assert-True $r1.HasFailures "Case 1: fresh subscription with 4/6 used must FAIL when needing 4 vCPUs"
    Write-Host "PASS 01: Fresh subscription without VM (insufficient quota fails)"

    # 2. Existing VM using 4/6 regional vCPUs (matching SKU -> PASS, additional required: 0)
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
    }
    $r2 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    $m2 = ($r2.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True (-not $r2.HasFailures) "Case 2: existing VM on 4/6 must PASS, got:`n$m2"
    Assert-True ($m2 -match "Regional quota: 4/6 used, additional required: 0") "Case 2: expected additional required: 0"
    Write-Host "PASS 02: Existing VM using 4/6 regional vCPUs"

    # 3. Existing VM with fully allocated regional quota (6/6 -> PASS, additional required: 0)
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
        usage = @(
            @{ name = @{ value = "cores" }; currentValue = 6; limit = 6 },
            @{ name = @{ value = "standardBasv2Family" }; currentValue = 10; limit = 10 }
        )
    }
    $r3 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    Assert-True (-not $r3.HasFailures) "Case 3: existing VM on 6/6 fully allocated must PASS"
    Write-Host "PASS 03: Existing VM with fully allocated regional quota (6/6)"

    # 4. Existing VM matching SKU message
    Assert-True ($m2 -match "Existing VM 'vm-homecare-dev' matches 'Standard_B4as_v2'") "Case 4: expected matching SKU OK message"
    Write-Host "PASS 04: Existing VM with matching SKU"

    # 5. Upsize within same family (4 -> 8 vCPUs: needs +4; on 4/6 fails, on 4/10 passes)
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
    }
    $r5a = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B8as_v2"
    Assert-True $r5a.HasFailures "Case 5a: upsize 4->8 on 4/6 regional must FAIL"
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
        usage = @(
            @{ name = @{ value = "cores" }; currentValue = 4; limit = 10 },
            @{ name = @{ value = "standardBasv2Family" }; currentValue = 4; limit = 10 }
        )
    }
    $r5b = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B8as_v2"
    Assert-True (-not $r5b.HasFailures) "Case 5b: upsize 4->8 on 4/10 regional+family must PASS"
    Write-Host "PASS 05: Upsize within same family (fails on 4/6, passes on 4/10)"

    # 6. Downsize (4 -> 2 vCPUs: additional required = 0 -> PASS even on 6/6)
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
        usage = @(
            @{ name = @{ value = "cores" }; currentValue = 6; limit = 6 },
            @{ name = @{ value = "standardBasv2Family" }; currentValue = 10; limit = 10 }
        )
    }
    $r6 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B2as_v2"
    Assert-True (-not $r6.HasFailures) "Case 6: downsize 4->2 on 6/6 must PASS"
    Write-Host "PASS 06: Downsize requires 0 additional quota"

    # 7. Cross-family resize (Standard_B4as_v2 -> Standard_D4s_v5: regional +0, target family DSv5 needs 4 > limit 2 -> FAIL)
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
    }
    $r7 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_D4s_v5"
    $m7 = ($r7.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True $r7.HasFailures "Case 7: cross-family resize with DSv5 limit 2 must FAIL"
    Assert-True ($m7 -match "standardDSv5Family") "Case 7: expected target family DSv5 failure message"
    Write-Host "PASS 07: Cross-family resize validates full target family quota"

    # 8. Different deployment region -> configuration drift FAIL
    Set-Case @{
        vm = @{ location = "southeastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
    }
    $r8 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    $m8 = ($r8.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True $r8.HasFailures "Case 8: VM in different region must FAIL"
    Assert-True ($m8 -match "Configuration drift") "Case 8: expected configuration drift message"
    Write-Host "PASS 08: Different deployment region detected as drift"

    # 9. Missing quota metadata (empty usage -> WARN, never treated as 0)
    Set-Case @{
        vm = $null
        usage = @()
    }
    $r9 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    $m9 = ($r9.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True ($m9 -match "empty/unknown") "Case 9: expected explicit unknown quota warning"
    Write-Host "PASS 09: Missing quota metadata reported explicitly as unknown"

    # 10. Failed Azure CLI call (AuthorizationFailed -> FAIL, NOT treated as ResourceNotFound!)
    Set-Case @{
        vm_show_error = "ERROR: (AuthorizationFailed) The client does not have authorization to perform action 'Microsoft.Compute/virtualMachines/read'."
    }
    $r10 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    $m10 = ($r10.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True $r10.HasFailures "Case 10: CLI AuthorizationFailed must FAIL"
    Assert-True ($m10 -match "AuthorizationFailed") "Case 10: must preserve actual Azure CLI stderr"
    Write-Host "PASS 10: Failed Azure CLI call preserves stderr and is not treated as ResourceNotFound"

    # 11. Existing VM in deallocated state: Azure vCPU quota includes deallocated VM cores!
    # Standard_B4as_v2 deallocated on 4/6 regional & 4/10 family -> additional required: 0 -> PASS
    Set-Case @{
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM deallocated" }
        usage = @(
            @{ name = @{ value = "cores" }; currentValue = 4; limit = 6 },
            @{ name = @{ value = "standardBasv2Family" }; currentValue = 4; limit = 10 }
        )
    }
    $r11 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    $m11 = ($r11.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True (-not $r11.HasFailures) "Case 11: deallocated matching VM on 4/6 regional & 4/10 family must PASS (cores already counted in quota), got:`n$m11"
    Assert-True ($m11 -match "Regional quota: 4/6 used, additional required: 0") "Case 11: expected Regional additional required: 0"
    Assert-True ($m11 -match "standardBasv2Family\): 4/10 used, additional required: 0") "Case 11: expected Family additional required: 0"
    Assert-True ($m11 -match "runtime capacity availability") "Case 11: should distinguish quota availability from runtime capacity availability"
    Write-Host "PASS 11: Existing VM in deallocated state (4/6 regional, 4/10 family -> additional required: 0)"

    # 12. Azure Policy region restriction check
    Set-Case @{
        policies = @(@{ displayName = "Allowed Locations"; parameters = @{ listOfAllowedLocations = @{ value = @("japanwest", "koreacentral") } } })
        vm = @{ location = "eastasia"; hardwareProfile = @{ vmSize = "Standard_B4as_v2" }; powerState = "VM running" }
    }
    $r12 = Test-AzureVmQuota -SubscriptionId "sub-1" -ResourceGroup "rg-homecare-dev" -Location "eastasia" -VmName "vm-homecare-dev" -VmSize "Standard_B4as_v2"
    $m12 = ($r12.Findings | ForEach-Object { $_.Message }) -join "`n"
    Assert-True $r12.HasFailures "Case 12: blocked policy region must FAIL"
    Assert-True ($m12 -match "Allowed Locations") "Case 12: expected policy name in failure"
    Write-Host "PASS 12: Azure Policy Allowed Locations restriction check"

    Write-Host "`nALL 12 QUOTA & POLICY REGRESSION TESTS PASSED."
}
finally {
    $env:PATH = $origPath
    Remove-Item Env:MOCK_QUOTA_STATE -ErrorAction SilentlyContinue
    Remove-Item -Path $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
}
