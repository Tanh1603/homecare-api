#Requires -Version 5.1
<#
.SYNOPSIS
    Automated mocked test suite for deploy/azure/bootstrap.ps1 and preflight.ps1.
    Uses a temporary stateful mock for `az` and `gh` — makes zero real Azure or GitHub calls.
#>

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$AzureDir = Split-Path -Parent $PSScriptRoot
$BootstrapScript = Join-Path $AzureDir 'bootstrap.ps1'
$PreflightScript = Join-Path $AzureDir 'preflight.ps1'

$TempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("homecare-az-test-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
$MockBin = Join-Path $TempRoot 'bin'
$StateFile = Join-Path $TempRoot 'state.json'
New-Item -ItemType Directory -Path $MockBin -Force | Out-Null

$MockPy = Join-Path $MockBin 'mock_cli.py'
@'
import json, os, sys

state_path = os.environ["MOCK_STATE_FILE"]
with open(state_path, "r", encoding="utf-8-sig") as f:
    state = json.load(f)

def save():
    with open(state_path, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2)

tool = sys.argv[1]
args = sys.argv[2:]
state["calls"].append([tool] + args)

def fail(msg, code=1):
    save()
    sys.stderr.write(msg + "\n")
    sys.exit(code)

def ok(obj=None):
    save()
    if obj is not None:
        if isinstance(obj, str):
            sys.stdout.write(obj + "\n")
        else:
            sys.stdout.write(json.dumps(obj) + "\n")
    sys.exit(0)

if tool == "az":
    if args[:2] == ["account", "show"]:
        ok(state["account"])
    if args[:3] == ["ad", "app", "list"]:
        ok(state.get("apps", []))
    if args[:2] == ["group", "exists"]:
        rg = args[args.index("--name") + 1]
        ok("true" if rg in state["rgs"] else "false")
    if args[:2] == ["group", "show"]:
        rg = args[args.index("--name") + 1]
        if rg in state["rgs"]:
            rg_loc = state.get("rg_locations", {}).get(rg, "southeastasia")
            ok({"name": rg, "location": rg_loc})
        fail("ResourceGroupNotFound", 3)
    if args[:2] == ["group", "create"]:
        rg = args[args.index("--name") + 1]
        state["mutations"].append(["az"] + args)
        if rg not in state["rgs"]:
            state["rgs"].append(rg)
        ok({"name": rg})
    if args[:2] == ["identity", "show"]:
        name = args[args.index("--name") + 1]
        if name in state["identities"]:
            ok(state["identities"][name])
        fail("ResourceNotFound", 3)
    if args[:2] == ["identity", "create"]:
        name = args[args.index("--name") + 1]
        state["mutations"].append(["az"] + args)
        idx = len(state["identities"]) + 1
        ident = {
            "clientId": f"00000000-0000-0000-0000-00000000000{idx}",
            "principalId": f"11111111-1111-1111-1111-11111111111{idx}",
            "id": f"/subscriptions/{state['account']['id']}/resourceGroups/rg-homecare-dev/providers/Microsoft.ManagedIdentity/userAssignedIdentities/{name}",
        }
        state["identities"][name] = ident
        ok(ident)
    if args[:3] == ["identity", "federated-credential", "list"]:
        id_name = args[args.index("--identity-name") + 1]
        ok(state["fics"].get(id_name, []))
    if args[:3] == ["identity", "federated-credential", "create"]:
        id_name = args[args.index("--identity-name") + 1]
        fic_name = args[args.index("--name") + 1]
        issuer = args[args.index("--issuer") + 1]
        subject = args[args.index("--subject") + 1]
        aud_flag = "--audiences" if "--audiences" in args else "--audience"
        aud = args[args.index(aud_flag) + 1]
        state["mutations"].append(["az"] + args)
        state["fics"].setdefault(id_name, []).append({
            "name": fic_name, "issuer": issuer, "subject": subject, "audiences": [aud]
        })
        ok({"name": fic_name})
    if args[:2] == ["vm", "show"]:
        vm_name = args[args.index("--name") + 1]
        if state.get("vm_exists") and vm_name == state.get("vm_name", "vm-homecare-dev"):
            ok({
                "id": f"/subscriptions/{state['account']['id']}/resourceGroups/rg-homecare-dev/providers/Microsoft.Compute/virtualMachines/{vm_name}",
                "name": vm_name,
                "location": state.get("vm_location", "eastasia"),
                "hardwareProfile": {"vmSize": "Standard_B4as_v2"},
                "powerState": "VM running",
                "identity": {"principalId": "vm-principal-9999"},
            })
        fail("ResourceNotFound: VM not found", 3)
    if args[:3] == ["policy", "assignment", "list"]:
        ok(state.get("policies", []))
    if args[:3] == ["role", "assignment", "list"]:
        a_flag = "--assignee-object-id" if "--assignee-object-id" in args else "--assignee"
        assignee = args[args.index(a_flag) + 1]
        scope = args[args.index("--scope") + 1]
        role = args[args.index("--role") + 1] if "--role" in args else None
        matches = [
            {"roleDefinitionName": r["role"], "scope": r["scope"], "principalId": r["assignee"]}
            for r in state["roles"]
            if r["assignee"] == assignee and r["scope"] == scope and (role is None or r["role"] == role)
        ]
        ok(matches)
    if args[:3] == ["role", "assignment", "create"]:
        a_flag = "--assignee-object-id" if "--assignee-object-id" in args else "--assignee"
        assignee = args[args.index(a_flag) + 1]
        scope = args[args.index("--scope") + 1]
        role = args[args.index("--role") + 1]
        state["mutations"].append(["az"] + args)
        state["roles"].append({"assignee": assignee, "scope": scope, "role": role})
        ok({"id": "role-1"})
    if args[:2] == ["account", "list-locations"]:
        ok([
            {"name": "taiwannorth", "displayName": "Taiwan North"},
            {"name": "southeastasia", "displayName": "Southeast Asia"},
            {"name": "eastasia", "displayName": "East Asia"},
        ])
    if args[:2] == ["vm", "list-skus"]:
        loc = args[args.index("--location") + 1]
        size = args[args.index("--size") + 1]
        ok(state.get("skus", [
            {
                "resourceType": "virtualMachines",
                "name": size,
                "family": "standardBasv2Family",
                "capabilities": [{"name": "vCPUs", "value": "4"}],
                "restrictions": [],
            }
        ]))
    if args[:2] == ["vm", "list-usage"]:
        ok([
            {"name": {"value": "cores", "localizedValue": "Total Regional vCPUs"}, "currentValue": 0, "limit": 10},
            {"name": {"value": "standardBasv2Family", "localizedValue": "Standard Basv2 Family vCPUs"}, "currentValue": 0, "limit": 10},
        ])
    if args[:2] == ["keyvault", "list"]:
        ok(state.get("keyvaults", []))
    fail(f"Unhandled az command: {args}", 2)

elif tool == "gh":
    if args[:2] == ["auth", "status"]:
        ok("Logged in to github.com as Tanh1603")
    if args[:1] == ["api"]:
        method = "GET"
        if "--method" in args:
            method = args[args.index("--method") + 1]
        endpoint = [a for a in args[1:] if not a.startswith("-") and a != method and not a.startswith("name=") and not a.startswith("deployment_branch_policy")][0]
        if method == "GET" and endpoint.endswith("/environments/azure-dev"):
            repo = endpoint.split("/environments/")[0]
            if repo in state["gh_envs"]:
                ok(state["gh_envs"][repo])
            fail("404 Not Found", 1)
        if method == "PUT" and endpoint.endswith("/environments/azure-dev"):
            repo = endpoint.split("/environments/")[0]
            state["mutations"].append(["gh"] + args)
            state["gh_envs"][repo] = {"name": "azure-dev", "protection_rules": []}
            ok(state["gh_envs"][repo])
        if method == "GET" and endpoint.endswith("/deployment-branch-policies"):
            repo = endpoint.split("/environments/")[0]
            ok({"branch_policies": state["gh_policies"].get(repo, [])})
        if method == "POST" and endpoint.endswith("/deployment-branch-policies"):
            repo = endpoint.split("/environments/")[0]
            body = json.loads(sys.stdin.read() or "{}")
            name_arg = body.get("name", "main")
            state["mutations"].append(["gh"] + args)
            state["gh_policies"].setdefault(repo, []).append({"name": name_arg})
            ok({"name": name_arg})
        if method == "GET" and endpoint.endswith("/variables"):
            repo = endpoint.split("/environments/")[0].replace("repos/", "", 1)
            ok({"variables": state["gh_vars"].get(repo, [])})
        if method == "GET" and endpoint.endswith("/secrets"):
            repo = endpoint.split("/environments/")[0].replace("repos/", "", 1)
            ok({"secrets": state["gh_secrets"].get(repo, [])})
        if method == "GET" and endpoint.startswith("repos/") and "/environments/" not in endpoint:
            ok({"id": 456789, "name": "homecare-api", "owner": {"id": 123456, "login": "Tanh1603"}})
        fail(f"Unhandled gh api: {args}", 2)
    if args[:2] == ["variable", "list"]:
        repo = args[args.index("--repo") + 1]
        ok(state["gh_vars"].get(repo, []))
    if args[:2] == ["variable", "set"]:
        var_name = args[2]
        val = args[args.index("--body") + 1]
        repo = args[args.index("--repo") + 1]
        state["mutations"].append(["gh"] + args)
        items = state["gh_vars"].setdefault(repo, [])
        for it in items:
            if it["name"] == var_name:
                it["value"] = val
                ok("updated")
        items.append({"name": var_name, "value": val})
        ok("created")
    if args[:2] == ["secret", "list"]:
        repo = args[args.index("--repo") + 1]
        ok(state["gh_secrets"].get(repo, []))
    if args[:2] == ["secret", "set"]:
        sec_name = args[2]
        repo = args[args.index("--repo") + 1]
        body = sys.stdin.read()
        state["mutations"].append(["gh", "secret", "set", sec_name, repo, len(body)])
        items = state["gh_secrets"].setdefault(repo, [])
        if not any(x["name"] == sec_name for x in items):
            items.append({"name": sec_name})
        ok("secret-set")
    fail(f"Unhandled gh command: {args}", 2)
'@ | Set-Content -Path $MockPy -Encoding UTF8

$IsWin = ($env:OS -eq "Windows_NT")
$PathSep = [System.IO.Path]::PathSeparator
if ($IsWin) {
@"
@echo off
python "%~dp0mock_cli.py" az %*
"@ | Set-Content -Path (Join-Path $MockBin 'az.cmd') -Encoding ASCII

@"
@echo off
python "%~dp0mock_cli.py" gh %*
"@ | Set-Content -Path (Join-Path $MockBin 'gh.cmd') -Encoding ASCII
} else {
    foreach ($t in @('az', 'gh')) {
        $p = Join-Path $MockBin $t
        "#!/usr/bin/env sh`nexec python3 `"`$(dirname `"`$0`")/mock_cli.py`" $t `"`$@`"`n" | Set-Content -Path $p -Encoding UTF8 -NoNewline
        & chmod +x $p
    }
}

function Reset-MockState {
    param([hashtable]$Overrides = @{})
    $base = @{
        account = @{ id = 'sub-1111'; tenantId = 'ten-2222'; name = 'Azure for Students' }
        apps = @()
        rgs = @()
        identities = @{}
        fics = @{}
        vm_exists = $false
        vm_name = 'vm-homecare-dev'
        keyvaults = @()
        roles = @()
        gh_envs = @{}
        gh_policies = @{}
        gh_vars = @{}
        gh_secrets = @{}
        calls = @()
        mutations = @()
    }
    foreach ($k in $Overrides.Keys) { $base[$k] = $Overrides[$k] }
    $base | ConvertTo-Json -Depth 10 | Set-Content -Path $StateFile -Encoding UTF8
}

function Get-MockState {
    Get-Content -Path $StateFile -Raw | ConvertFrom-Json
}

function Assert-True {
    param([bool]$Cond, [string]$Msg)
    if (-not $Cond) { throw "ASSERTION FAILED: $Msg" }
}

$origPath = $env:PATH
$env:PATH = "$MockBin$PathSep$origPath"
$env:MOCK_STATE_FILE = $StateFile

try {
    Write-Host "=== Test 1: -WhatIf performs zero mutations ==="
    Reset-MockState
    $out1 = & $BootstrapScript -RoleScope infra -GitHubRepo homecare-api -WhatIf *>&1 | Out-String
    $st1 = Get-MockState
    Assert-True ($st1.mutations.Count -eq 0) "Expected 0 mutations in -WhatIf mode, got $($st1.mutations.Count)"
    Write-Host "PASS: Test 1 (-WhatIf zero mutations)"

    Write-Host "=== Test 2: Fresh infra run creates all resources ==="
    Reset-MockState
    $out2 = & $BootstrapScript -RoleScope infra -GitHubRepo homecare-api -IdentityName id-homecare-infra-dev *>&1 | Out-String
    $st2 = Get-MockState
    Assert-True ($st2.rgs -contains 'rg-homecare-dev') "RG should be created"
    Assert-True ($st2.identities.PSObject.Properties.Name -contains 'id-homecare-infra-dev') "Infra identity should be created"
    Assert-True ($st2.roles.Count -eq 1 -and $st2.roles[0].role -eq 'Contributor') "RG Contributor role should be assigned"
    Assert-True ($out2 -match 'Failed\s*:\s*0') "Expected Failed: 0"
    Write-Host "PASS: Test 2 (fresh infra creation)"

    Write-Host "=== Test 3: Repeated infra run is idempotent (0 mutations, 0 duplicates) ==="
    $st2.mutations = @()
    $st2 | ConvertTo-Json -Depth 10 | Set-Content -Path $StateFile -Encoding UTF8
    $out3 = & $BootstrapScript -RoleScope infra -GitHubRepo homecare-api -IdentityName id-homecare-infra-dev *>&1 | Out-String
    $st3 = Get-MockState
    Assert-True ($st3.mutations.Count -eq 0) "Expected 0 mutations on repeated run, got $($st3.mutations.Count)"
    Assert-True ($st3.fics.'id-homecare-infra-dev'.Count -eq 1) "Expected 1 OIDC credential (no duplicates)"
    Assert-True ($out3 -match 'Created\s*:\s*0') "Expected Created: 0 on repeated run"
    Write-Host "PASS: Test 3 (idempotent repeat)"

    Write-Host "=== Test 4: Existing RG/Env/AppReg + drifting AZURE_CLIENT_ID skipped without -Force ==="
    Reset-MockState -Overrides @{
        rgs = @('rg-homecare-dev')
        apps = @(@{ appId = 'manual-app-9999'; displayName = 'homecare-manual-sp' })
        gh_envs = @{ 'repos/Tanh1603/homecare-api' = @{ name = 'azure-dev'; protection_rules = @(@{ type = 'required_reviewers' }) } }
        gh_policies = @{ 'repos/Tanh1603/homecare-api' = @(@{ name = 'main' }) }
        gh_vars = @{ 'Tanh1603/homecare-api' = @(@{ name = 'AZURE_CLIENT_ID'; value = 'manual-app-9999' }) }
        vm_exists = $true
    }
    $out4 = & $BootstrapScript -RoleScope api-deploy -GitHubRepo homecare-api -IdentityName id-homecare-api-deploy-dev *>&1 | Out-String
    $st4 = Get-MockState
    $clientVar4 = ($st4.gh_vars.'Tanh1603/homecare-api' | Where-Object { $_.name -eq 'AZURE_CLIENT_ID' }).value
    Assert-True ($clientVar4 -eq 'manual-app-9999') "AZURE_CLIENT_ID must NOT be overwritten without -Force (got $clientVar4)"
    Assert-True ($out4 -match 'manual-app-9999') "Should report existing App Registration / drift"
    Assert-True ($st4.roles.Count -eq 1 -and $st4.roles[0].role -eq 'Virtual Machine Contributor') "api-deploy must get VM Contributor"
    Assert-True ($st4.roles[0].scope -match '/virtualMachines/vm-homecare-dev$') "api-deploy role must be scoped to VM"
    Write-Host "PASS: Test 4 (existing resources preserved, drift skipped without -Force)"

    Write-Host "=== Test 5: Drifting AZURE_CLIENT_ID updated WITH -Force ==="
    $out5 = & $BootstrapScript -RoleScope api-deploy -GitHubRepo homecare-api -IdentityName id-homecare-api-deploy-dev -Force *>&1 | Out-String
    $st5 = Get-MockState
    $clientVar5 = ($st5.gh_vars.'Tanh1603/homecare-api' | Where-Object { $_.name -eq 'AZURE_CLIENT_ID' }).value
    $expectedId5 = $st5.identities.'id-homecare-api-deploy-dev'.clientId
    Assert-True ($clientVar5 -eq $expectedId5) "AZURE_CLIENT_ID should update to $expectedId5 with -Force (got $clientVar5)"
    Write-Host "PASS: Test 5 (drift updated with -Force)"

    Write-Host "=== Test 6: Partial setup (ai-deploy when VM/KV do not exist yet) skips VM & KV RBAC cleanly ==="
    Reset-MockState -Overrides @{ rgs = @('rg-homecare-dev'); vm_exists = $false; keyvaults = @() }
    $out6 = & $BootstrapScript -RoleScope ai-deploy -GitHubRepo homecare-ai-agent -IdentityName id-homecare-ai-deploy-dev *>&1 | Out-String
    $st6 = Get-MockState
    Assert-True ($st6.roles.Count -eq 0) "No VM/KV role should be assigned when VM/KV are missing"
    Assert-True ($out6 -match 'Skipped\s*:\s*2') "Expected Skipped: 2 for missing VM & KV roles"
    Assert-True ($out6 -match 'Failed\s*:\s*0') "Expected Failed: 0"
    Write-Host "PASS: Test 6 (partial setup with missing VM & Key Vault)"

    Write-Host "=== Test 7: Read-only preflight.ps1 makes 0 mutations and never prints secrets ==="
    $st5.gh_secrets = @{ 'Tanh1603/homecare-api' = @(@{ name = 'AZURE_VM_SSH_PUBLIC_KEY' }, @{ name = 'AZURE_ENV_FILE' }) }
    $st5.mutations = @()
    $st5 | ConvertTo-Json -Depth 10 | Set-Content -Path $StateFile -Encoding UTF8
    $out7 = & $PreflightScript *>&1 | Out-String
    $st7 = Get-MockState
    Assert-True ($st7.mutations.Count -eq 0) "preflight.ps1 must make 0 mutations, got $($st7.mutations.Count)"
    Assert-True ($out7 -match 'AZURE_VM_SSH_PUBLIC_KEY') "preflight should report SSH secret presence"
    Assert-True ($out7 -match 'AZURE_ENV_FILE') "preflight should report AZURE_ENV_FILE secret presence"
    Assert-True ($out7 -match 'homecare-manual-sp') "preflight should report existing manual App Registration"
    Write-Host "PASS: Test 7 (read-only preflight)"

    Write-Host "=== Test 8: sync-env.ps1 validates placeholders, supports -WhatIf, and uploads via stdin ==="
    $SyncScript = Join-Path $AzureDir 'sync-env.ps1'
    $BadEnv = Join-Path $TempRoot 'bad.env'
    "HOMECARE_DOMAIN=replace_with_domain" | Set-Content -Path $BadEnv -Encoding UTF8
    $badFailed = $false
    try { & $SyncScript -EnvFile $BadEnv *>&1 | Out-Null } catch { $badFailed = $true }
    Assert-True $badFailed "sync-env.ps1 must reject missing/placeholder env file"

    $GoodEnv = Join-Path $TempRoot 'good.env'
    @(
        "HOMECARE_DOMAIN=homecare.southeastasia.cloudapp.azure.com",
        "GHCR_OWNER=tanh1603",
        "EUREKA_USERNAME=eureka",
        "EUREKA_PASSWORD=secret-eureka",
        "INTERNAL_GATEWAY_SECRET=secret-gw",
        "INTERNAL_WORKLOAD_TOKEN=secret-wl",
        "CORS_ALLOWED_ORIGINS=https://app.homecare.vn",
        "REDIS_URL=rediss://default:pw@redis.aivencloud.com:1234/0",
        "RABBITMQ_URL=amqps://u:pw@host.cloudamqp.com/vhost",
        "HOUSEHOLD_DB_URL=jdbc:postgresql://ep.neon.tech/household_db?sslmode=require&channel_binding=require",
        "HOUSEHOLD_DB_USER=neon_user",
        "HOUSEHOLD_DB_PASSWORD=neon_pw",
        "PROVIDER_DB_URL=jdbc:postgresql://ep.neon.tech/provider_db?sslmode=require",
        "PROVIDER_DB_USER=neon_user",
        "PROVIDER_DB_PASSWORD=neon_pw",
        "BOOKING_DB_URL=jdbc:postgresql://ep.neon.tech/booking_db?sslmode=require",
        "BOOKING_DB_USER=neon_user",
        "BOOKING_DB_PASSWORD=neon_pw",
        "COMMERCE_DB_URL=jdbc:postgresql://ep.neon.tech/commerce_db?sslmode=require",
        "COMMERCE_DB_USER=neon_user",
        "COMMERCE_DB_PASSWORD=neon_pw",
        "REVIEW_DB_URL=jdbc:postgresql://ep.neon.tech/review_db?sslmode=require",
        "REVIEW_DB_USER=neon_user",
        "REVIEW_DB_PASSWORD=neon_pw",
        "NOTIFICATION_DB_URL=jdbc:postgresql://ep.neon.tech/notification_db?sslmode=require",
        "NOTIFICATION_DB_USER=neon_user",
        "NOTIFICATION_DB_PASSWORD=neon_pw",
        "MEDIA_DB_URL=jdbc:postgresql://ep.neon.tech/media_db?sslmode=require",
        "MEDIA_DB_USER=neon_user",
        "MEDIA_DB_PASSWORD=neon_pw",
        "SUPABASE_URL=https://demo.supabase.co",
        "SUPABASE_SECRET_KEY=sb_secret_demo",
        "SUPABASE_JWKS_URI=https://demo.supabase.co/auth/v1/.well-known/jwks.json",
        "SUPABASE_JWT_ISSUER=https://demo.supabase.co/auth/v1",
        "VNPAY_TMN_CODE=DEMO1234",
        "VNPAY_HASH_SECRET=vnpay-demo-secret",
        "VNPAY_RETURN_URL=https://app.homecare.vn/orders/payment-result"
    ) -join "`n" | Set-Content -Path $GoodEnv -Encoding UTF8

    Reset-MockState
    $out8w = & $SyncScript -EnvFile $GoodEnv -WhatIf *>&1 | Out-String
    $st8w = Get-MockState
    Assert-True ($st8w.mutations.Count -eq 0) "sync-env.ps1 -WhatIf must make 0 mutations"
    Assert-True ($out8w -notmatch 'secret-eureka') "sync-env.ps1 must never print secret values"

    $out8 = & $SyncScript -EnvFile $GoodEnv *>&1 | Out-String
    $st8 = Get-MockState
    Assert-True ($st8.mutations.Count -eq 1) "sync-env.ps1 should perform 1 gh secret set call"
    Assert-True ($out8 -notmatch 'secret-eureka') "sync-env.ps1 must never print secret values"
    Write-Host "PASS: Test 8 (sync-env.ps1 validation, -WhatIf, and stdin upload)"

    Write-Host "=== Test 9: -UseImmutableOidc uses repo:OWNER@OWNER_ID/REPO@REPO_ID:environment:ENV & VM gets Key Vault Secrets User ==="
    Reset-MockState -Overrides @{
        rgs = @('rg-homecare-dev')
        vm_exists = $true
        keyvaults = @(@{ name = 'kv-hc-dev-12345678' })
    }
    $out9 = & $BootstrapScript -RoleScope api-deploy -GitHubRepo homecare-api -IdentityName id-homecare-api-deploy-dev -UseImmutableOidc *>&1 | Out-String
    $st9 = Get-MockState
    $ficSub9 = $st9.fics.'id-homecare-api-deploy-dev'[0].subject
    Assert-True ($ficSub9 -eq 'repo:Tanh1603@123456/homecare-api@456789:environment:azure-dev') "Unexpected immutable OIDC subject: $ficSub9"
    $vmKvRole9 = $st9.roles | Where-Object { $_.assignee -eq 'vm-principal-9999' -and $_.role -eq 'Key Vault Secrets User' }
    Assert-True ($null -ne $vmKvRole9) "VM System-Assigned Managed Identity must receive Key Vault Secrets User on Key Vault"
    $bicepText = Get-Content -Path (Join-Path $AzureDir 'main.bicep') -Raw
    Assert-True ($bicepText -notmatch 'Microsoft\.Authorization/roleAssignments') "main.bicep must not create roleAssignments (Contributor lacks roleAssignments/write)"
    Write-Host "PASS: Test 9 (immutable OIDC subject format & post-provision VM Key Vault RBAC)"

    Write-Host "=== Test 10: Existing RG in southeastasia reused when deploying to eastasia; restricted SKU fails preflight ==="
    Reset-MockState -Overrides @{
        rgs = @('rg-homecare-dev')
        rg_locations = @{ 'rg-homecare-dev' = 'southeastasia' }
        skus = @(@{
            resourceType = 'virtualMachines'
            name = 'Standard_B4as_v2'
            family = 'standardBasv2Family'
            capabilities = @(@{ name = 'vCPUs'; value = '4' })
            restrictions = @(@{ type = 'Location'; reasonCode = 'NotAvailableForSubscription' })
        })
    }
    $out10b = & $BootstrapScript -RoleScope infra -Location eastasia -WhatIf *>&1 | Out-String
    Assert-True ($out10b -match "metadata location='southeastasia'; target deployment region='eastasia'") "Expected RG metadata location reuse message"
    Assert-True ($out10b -match "restricted in 'eastasia'") "Expected SKU restriction warning"

    $prefFailed = $false
    $out10p = & $PreflightScript -Location eastasia *>&1 | Out-String
    if ($LASTEXITCODE -ne 0) { $prefFailed = $true }
    Assert-True $prefFailed "preflight.ps1 must fail when VM SKU is restricted"
    Assert-True ($out10p -match "restricted in 'eastasia'") "preflight.ps1 must report SKU restriction explicitly"
    Write-Host "PASS: Test 10 (cross-region RG reuse + dynamic SKU restriction detection)"

    Write-Host "`nALL 10 BOOTSTRAP/PREFLIGHT/SYNC-ENV MOCKED TESTS PASSED."
}
finally {
    $env:PATH = $origPath
    Remove-Item Env:MOCK_STATE_FILE -ErrorAction SilentlyContinue
    Remove-Item -Path $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
}
