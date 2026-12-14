# Regression tests for E2E preflight config resolution and runner safety guards.
Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$scriptsDir = $PSScriptRoot
$e2eDir = Split-Path -Parent $scriptsDir
$preflight = Join-Path $scriptsDir "preflight.ps1"
$e2eRunner = Join-Path $scriptsDir "e2e.ps1"

function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw "ASSERTION FAILED: $Message" }
}

$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("homecare-e2e-guard-test-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

try {
    # 1. Custom -EnvFile values must be resolved and emitted identically for Python consumers
    $customEnv = Join-Path $tmpDir "custom.env"
    $resolvedOut = Join-Path $tmpDir "resolved.json"
    @"
HOMECARE_ENV=E2E
E2E_COMPOSE_PROJECT=homecare-e2e
E2E_DOCKER_CONTEXT_ALLOWLIST=desktop-linux,default
E2E_POSTGRES_PORT=19432
E2E_REDIS_PORT=19379
E2E_RABBITMQ_PORT=19673
E2E_RABBITMQ_MGMT_PORT=29672
E2E_GATEWAY_PORT=19080
E2E_AI_PORT=19000
E2E_JWKS_PORT=19090
E2E_AUTH_MODE=local-jwks
E2E_SUPABASE_URL=http://e2e-jwks:8090
E2E_SUPABASE_JWKS_URI=http://e2e-jwks:8090/auth/v1/.well-known/jwks.json
E2E_SUPABASE_JWT_ISSUER=http://e2e-jwks:8090/auth/v1
E2E_SUPABASE_JWT_AUDIENCE=authenticated
E2E_VNPAY_PAY_URL=https://sandbox.vnpayment.vn/paymentv2/vpcpay.html
"@ | Set-Content -Path $customEnv -Encoding UTF8

    & powershell -NoProfile -ExecutionPolicy Bypass -File $preflight -EnvFile $customEnv -ResolvedOutPath $resolvedOut | Out-Null
    Assert-True ($LASTEXITCODE -eq 0) "Custom valid -EnvFile should pass preflight"
    $resolved = Get-Content $resolvedOut -Raw | ConvertFrom-Json
    Assert-True ($resolved.E2E_GATEWAY_URL -eq "http://127.0.0.1:19080") "Resolved E2E_GATEWAY_URL mismatch: $($resolved.E2E_GATEWAY_URL)"
    Assert-True ($resolved.E2E_JWKS_URL -eq "http://127.0.0.1:19090") "Resolved E2E_JWKS_URL mismatch: $($resolved.E2E_JWKS_URL)"
    Assert-True ($resolved.E2E_AI_URL -eq "http://127.0.0.1:19000") "Resolved E2E_AI_URL mismatch: $($resolved.E2E_AI_URL)"

    # 2. Mismatched or DEV E2E_GATEWAY_URL override must fail closed
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $env:E2E_GATEWAY_URL = "http://localhost:8080"
    & powershell -NoProfile -ExecutionPolicy Bypass -File $preflight -EnvFile $customEnv *> $null
    $devCode = $LASTEXITCODE
    $env:E2E_GATEWAY_URL = "http://127.0.0.1:19999"
    & powershell -NoProfile -ExecutionPolicy Bypass -File $preflight -EnvFile $customEnv *> $null
    $mismatchCode = $LASTEXITCODE
    Remove-Item Env:E2E_GATEWAY_URL -ErrorAction SilentlyContinue
    $ErrorActionPreference = $prevEap

    Assert-True ($devCode -ne 0) "DEV E2E_GATEWAY_URL (8080) must be rejected"
    Assert-True ($mismatchCode -ne 0) "Mismatched E2E_GATEWAY_URL port must be rejected"

    # 3. External suites must never return PASS (must return BLOCKED exit 2)
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    & powershell -NoProfile -ExecutionPolicy Bypass -File $e2eRunner run -Suite external-supabase -EnvFile $customEnv *> $null
    $supaCode = $LASTEXITCODE
    & powershell -NoProfile -ExecutionPolicy Bypass -File $e2eRunner run -Suite external-vnpay -EnvFile $customEnv *> $null
    $vnpayCode = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    Assert-True ($supaCode -eq 2) "external-supabase must exit 2 (BLOCKED), got $supaCode"
    Assert-True ($vnpayCode -eq 2) "external-vnpay must exit 2 (BLOCKED), got $vnpayCode"

    # 4. Verify CLEANUP_FAILED branch in e2e.ps1 sets overallStatus=FAIL and exitCode=1
    $e2eText = Get-Content $e2eRunner -Raw
    Assert-True ($e2eText -match 'CLEANUP_FAILED' -and $e2eText -match 'overallStatus = "FAIL"' -and $e2eText -match 'exitCode = 1') "e2e.ps1 must fail non-zero on CLEANUP_FAILED"

    Write-Output "E2E GUARD REGRESSION TESTS PASSED (4/4)"
    exit 0
} finally {
    if (Test-Path $tmpDir) { Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue }
}
