param(
    [string]$EnvFile = "",
    [switch]$ForCleanup,
    [switch]$RequireExternalSupabase,
    [switch]$RequireExternalVnpay,
    [string]$ResolvedOutPath = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

# Known non-E2E Supabase projects that MUST NEVER be targeted by E2E or cleanup
$ForbiddenSupabaseProjectIds = @(
    "ykmyjuontzgseaqcxqok", # HomeCare DEV/shared
    "vfnjhcnxezrnvyuxqqra",
    "cvkrlbdpwhftcrjpvbzl"
)

function Read-EnvFile([string]$Path) {
    $map = @{}
    if (-not (Test-Path $Path)) { return $map }
    foreach ($rawLine in Get-Content $Path) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith("#")) { continue }
        $idx = $line.IndexOf("=")
        if ($idx -lt 1) { continue }
        $k = $line.Substring(0, $idx).Trim()
        $v = $line.Substring($idx + 1).Trim().Trim('"').Trim("'")
        $map[$k] = $v
    }
    return $map
}

function Get-EffectiveValue([hashtable]$FileMap, [string]$Key, [string]$DefaultValue = "") {
    $envVal = [Environment]::GetEnvironmentVariable($Key)
    if (-not [string]::IsNullOrWhiteSpace($envVal)) { return $envVal.Trim() }
    if ($FileMap.ContainsKey($Key) -and -not [string]::IsNullOrWhiteSpace($FileMap[$Key])) {
        return $FileMap[$Key]
    }
    return $DefaultValue
}

function Get-UriOrigin([string]$RawUrl) {
    $parsed = $null
    if (-not [Uri]::TryCreate($RawUrl, [UriKind]::Absolute, [ref]$parsed)) {
        return $null
    }
    return ("{0}://{1}" -f $parsed.Scheme.ToLowerInvariant(), $parsed.Authority.ToLowerInvariant())
}

$e2eDir = Split-Path -Parent $PSScriptRoot
$composeFile = Join-Path $e2eDir "compose.e2e.yml"

if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $candidate = Join-Path $e2eDir ".env.e2e"
    if (Test-Path $candidate) {
        $EnvFile = $candidate
    } else {
        $EnvFile = Join-Path $e2eDir ".env.e2e.example"
    }
}

$fileValues = Read-EnvFile $EnvFile
$errors = New-Object System.Collections.Generic.List[string]

$homecareEnv = (Get-EffectiveValue $fileValues "HOMECARE_ENV" "").ToUpperInvariant()
$composeProject = Get-EffectiveValue $fileValues "E2E_COMPOSE_PROJECT" ""
$allowedContextsRaw = Get-EffectiveValue $fileValues "E2E_DOCKER_CONTEXT_ALLOWLIST" "desktop-linux,default"
$allowedContexts = @($allowedContextsRaw.Split(",") | ForEach-Object { $_.Trim() } | Where-Object { $_ })

$authMode = (Get-EffectiveValue $fileValues "E2E_AUTH_MODE" "local-jwks").ToLowerInvariant()
$allowedSupaRaw = Get-EffectiveValue $fileValues "E2E_ALLOWED_SUPABASE_PROJECT_IDS" ""
$allowedSupaIds = @($allowedSupaRaw.Split(",") | ForEach-Object { $_.Trim().ToLowerInvariant() } | Where-Object { $_ })

$supabaseUrl = Get-EffectiveValue $fileValues "E2E_SUPABASE_URL" ""
$jwksUri = Get-EffectiveValue $fileValues "E2E_SUPABASE_JWKS_URI" ""
$jwtIssuer = Get-EffectiveValue $fileValues "E2E_SUPABASE_JWT_ISSUER" ""
$jwtAudience = Get-EffectiveValue $fileValues "E2E_SUPABASE_JWT_AUDIENCE" ""

$vnpayUrl = Get-EffectiveValue $fileValues "E2E_VNPAY_PAY_URL" "https://sandbox.vnpayment.vn/paymentv2/vpcpay.html"
$vnpayTmn = Get-EffectiveValue $fileValues "E2E_VNPAY_TMN_CODE" ""
$vnpaySecret = Get-EffectiveValue $fileValues "E2E_VNPAY_HASH_SECRET" ""
$vnpayReturnUrl = Get-EffectiveValue $fileValues "E2E_VNPAY_RETURN_URL" ""
$vnpayExternal = (Get-EffectiveValue $fileValues "E2E_EXTERNAL_VNPAY_ENABLED" "false").ToLowerInvariant()

$ports = @{
    E2E_POSTGRES_PORT      = Get-EffectiveValue $fileValues "E2E_POSTGRES_PORT" ""
    E2E_REDIS_PORT         = Get-EffectiveValue $fileValues "E2E_REDIS_PORT" ""
    E2E_RABBITMQ_PORT      = Get-EffectiveValue $fileValues "E2E_RABBITMQ_PORT" ""
    E2E_RABBITMQ_MGMT_PORT = Get-EffectiveValue $fileValues "E2E_RABBITMQ_MGMT_PORT" ""
    E2E_GATEWAY_PORT       = Get-EffectiveValue $fileValues "E2E_GATEWAY_PORT" ""
    E2E_AI_PORT            = Get-EffectiveValue $fileValues "E2E_AI_PORT" ""
    E2E_JWKS_PORT          = Get-EffectiveValue $fileValues "E2E_JWKS_PORT" ""
}
$forbiddenDevPorts = @("5432", "6379", "5672", "15672", "8080", "8000", "3000")

# 1. Environment & Compose project identity
if ($homecareEnv -ne "E2E") {
    $errors.Add("Refused: HOMECARE_ENV must resolve to 'E2E' (resolved: '$homecareEnv').")
}
if ($composeProject -ne "homecare-e2e") {
    $errors.Add("Refused: E2E_COMPOSE_PROJECT must resolve to 'homecare-e2e' (resolved: '$composeProject').")
}
if (-not (Test-Path $composeFile)) {
    $errors.Add("Refused: Missing compose file at $composeFile.")
} else {
    $composeText = Get-Content $composeFile -Raw
    if ($composeText -notmatch "(?m)^name:\s*homecare-e2e\s*$") {
        $errors.Add("Refused: compose.e2e.yml must declare 'name: homecare-e2e'.")
    }
    # Ensure all host port mappings bind to loopback (127.0.0.1)
    foreach ($line in (Get-Content $composeFile)) {
        if ($line -match '^\s*-\s*"([^"]+:\d+)"\s*$') {
            $mapping = $Matches[1]
            if (-not $mapping.StartsWith("127.0.0.1:")) {
                $errors.Add("Refused: Host port mapping '$mapping' in compose.e2e.yml must bind to 127.0.0.1.")
            }
        }
    }
}

# 2. Docker context verification
$dockerCtx = (docker context show 2>$null | Out-String).Trim()
if ([string]::IsNullOrWhiteSpace($dockerCtx)) {
    $errors.Add("Refused: Unable to verify active Docker context ('docker context show' returned empty).")
} elseif ($allowedContexts -notcontains $dockerCtx) {
    $errors.Add("Refused: Active Docker context '$dockerCtx' is not in E2E_DOCKER_CONTEXT_ALLOWLIST ($($allowedContexts -join ',')).")
}

# 3. Port isolation & collision checks
$seenPorts = @{}
foreach ($kv in $ports.GetEnumerator()) {
    $val = $kv.Value
    $num = 0
    if ([string]::IsNullOrWhiteSpace($val) -or -not [int]::TryParse($val, [ref]$num) -or $num -lt 1024 -or $num -gt 65535) {
        $errors.Add("Refused: $($kv.Key) must be a valid unprivileged port 1024-65535 (resolved: '$val').")
        continue
    }
    if ($forbiddenDevPorts -contains $val) {
        $errors.Add("Refused: $($kv.Key) cannot use DEV default port $val.")
    }
    if ($seenPorts.ContainsKey($val)) {
        $errors.Add("Refused: Port collision between $($seenPorts[$val]) and $($kv.Key) on port $val.")
    } else {
        $seenPorts[$val] = $kv.Key
    }
}

# 3b. Validate explicit Python runner URL overrides (E2E_GATEWAY_URL, E2E_JWKS_URL, E2E_AI_URL)
$urlOverrides = @(
    @{ Name = "E2E_GATEWAY_URL"; ExpectedPort = $ports.E2E_GATEWAY_PORT },
    @{ Name = "E2E_JWKS_URL";    ExpectedPort = $ports.E2E_JWKS_PORT },
    @{ Name = "E2E_AI_URL";      ExpectedPort = $ports.E2E_AI_PORT }
)
foreach ($ov in $urlOverrides) {
    $rawOverride = Get-EffectiveValue $fileValues $ov.Name ""
    if ([string]::IsNullOrWhiteSpace($rawOverride)) { continue }
    $parsedOv = $null
    if (-not [Uri]::TryCreate($rawOverride, [UriKind]::Absolute, [ref]$parsedOv) -or $parsedOv.Scheme -ne "http") {
        $errors.Add("Refused: $($ov.Name) must be an absolute http:// loopback URL (resolved: '$rawOverride').")
        continue
    }
    if ($parsedOv.Host.ToLowerInvariant() -notin @("127.0.0.1", "localhost")) {
        $errors.Add("Refused: $($ov.Name) must target loopback 127.0.0.1 or localhost (resolved host: '$($parsedOv.Host)').")
    }
    $ovPortStr = $parsedOv.Port.ToString()
    if ($forbiddenDevPorts -contains $ovPortStr) {
        $errors.Add("Refused: $($ov.Name) targets forbidden DEV port $ovPortStr (resolved: '$rawOverride').")
    }
    if (-not [string]::IsNullOrWhiteSpace($ov.ExpectedPort) -and $ovPortStr -ne $ov.ExpectedPort) {
        $errors.Add("Refused: $($ov.Name) port $ovPortStr does not match configured E2E port $($ov.ExpectedPort).")
    }
}

# 4. Auth identity & issuer/JWKS/URL consistency
$urlOrigin = Get-UriOrigin $supabaseUrl
$jwksOrigin = Get-UriOrigin $jwksUri
$issuerOrigin = Get-UriOrigin $jwtIssuer

if (-not $urlOrigin -or -not $jwksOrigin -or -not $issuerOrigin) {
    $errors.Add("Refused: E2E_SUPABASE_URL, E2E_SUPABASE_JWKS_URI, and E2E_SUPABASE_JWT_ISSUER must be valid absolute URIs.")
} elseif (($urlOrigin -ne $jwksOrigin) -or ($urlOrigin -ne $issuerOrigin)) {
    $errors.Add("Refused: Auth origin mismatch across URL ($urlOrigin), JWKS ($jwksOrigin), and Issuer ($issuerOrigin).")
}
if ([string]::IsNullOrWhiteSpace($jwtAudience)) {
    $errors.Add("Refused: E2E_SUPABASE_JWT_AUDIENCE must not be empty.")
}

if ($RequireExternalSupabase -and $authMode -ne "supabase-e2e") {
    $errors.Add("Refused: External Supabase suite requires E2E_AUTH_MODE=supabase-e2e (resolved: '$authMode').")
}

if ($authMode -eq "local-jwks") {
    if ($urlOrigin -ne "http://e2e-jwks:8090") {
        $errors.Add("Refused: E2E_AUTH_MODE=local-jwks must target internal container origin 'http://e2e-jwks:8090' (resolved: '$urlOrigin').")
    }
} elseif ($authMode -eq "supabase-e2e") {
    $parsedSupa = $null
    if (-not [Uri]::TryCreate($supabaseUrl, [UriKind]::Absolute, [ref]$parsedSupa) -or $parsedSupa.Scheme -ne "https" -or -not $parsedSupa.Host.EndsWith(".supabase.co")) {
        $errors.Add("Refused: E2E_AUTH_MODE=supabase-e2e requires an https://<project-ref>.supabase.co URL.")
    } else {
        $projectRef = $parsedSupa.Host.Split(".")[0].ToLowerInvariant()
        if ($ForbiddenSupabaseProjectIds -contains $projectRef) {
            $errors.Add("Refused: Supabase project '$projectRef' is on the non-E2E denylist (DEV/shared/prod).")
        }
        if ($allowedSupaIds.Count -eq 0 -or ($allowedSupaIds -notcontains $projectRef)) {
            $errors.Add("Refused: Supabase project '$projectRef' is not in explicit E2E_ALLOWED_SUPABASE_PROJECT_IDS allowlist.")
        }
    }
} else {
    $errors.Add("Refused: Unsupported E2E_AUTH_MODE '$authMode' (expected 'local-jwks' or 'supabase-e2e').")
}

# 5. Exact VNPay Sandbox hostname validation
$parsedVnpay = $null
if (-not [Uri]::TryCreate($vnpayUrl, [UriKind]::Absolute, [ref]$parsedVnpay) -or $parsedVnpay.Scheme -ne "https" -or $parsedVnpay.Host.ToLowerInvariant() -ne "sandbox.vnpayment.vn") {
    $errors.Add("Refused: E2E_VNPAY_PAY_URL must use https://sandbox.vnpayment.vn (resolved: '$vnpayUrl').")
}

if ($RequireExternalVnpay -or $vnpayExternal -eq "true") {
    if ([string]::IsNullOrWhiteSpace($vnpayTmn) -or $vnpayTmn -eq "HOMECARE01") {
        $errors.Add("Refused: External VNPay Sandbox suite requires real sandbox E2E_VNPAY_TMN_CODE (placeholder rejected).")
    }
    if ([string]::IsNullOrWhiteSpace($vnpaySecret) -or $vnpaySecret -eq "HOMECARE_VNPAY_SANDBOX_SECRET_KEY_2026") {
        $errors.Add("Refused: External VNPay Sandbox suite requires real sandbox E2E_VNPAY_HASH_SECRET (placeholder rejected).")
    }
    $parsedRet = $null
    if (-not [Uri]::TryCreate($vnpayReturnUrl, [UriKind]::Absolute, [ref]$parsedRet) -or $parsedRet.Scheme -ne "https" -or $parsedRet.Host -in @("localhost", "127.0.0.1")) {
        $errors.Add("Refused: External VNPay Sandbox suite requires a public HTTPS E2E_VNPAY_RETURN_URL.")
    }
}

if ($errors.Count -gt 0) {
    foreach ($err in $errors) {
        Write-Error $err
    }
    exit 1
}

$resolvedGatewayUrl = Get-EffectiveValue $fileValues "E2E_GATEWAY_URL" ("http://127.0.0.1:" + $ports.E2E_GATEWAY_PORT)
$resolvedJwksUrl = Get-EffectiveValue $fileValues "E2E_JWKS_URL" ("http://127.0.0.1:" + $ports.E2E_JWKS_PORT)
$resolvedAiUrl = Get-EffectiveValue $fileValues "E2E_AI_URL" ("http://127.0.0.1:" + $ports.E2E_AI_PORT)

if (-not [string]::IsNullOrWhiteSpace($ResolvedOutPath)) {
    $resolvedDir = Split-Path -Parent $ResolvedOutPath
    if (-not [string]::IsNullOrWhiteSpace($resolvedDir)) {
        New-Item -ItemType Directory -Force -Path $resolvedDir | Out-Null
    }
    @{
        E2E_GATEWAY_PORT = $ports.E2E_GATEWAY_PORT
        E2E_JWKS_PORT    = $ports.E2E_JWKS_PORT
        E2E_AI_PORT      = $ports.E2E_AI_PORT
        E2E_GATEWAY_URL  = $resolvedGatewayUrl
        E2E_JWKS_URL     = $resolvedJwksUrl
        E2E_AI_URL       = $resolvedAiUrl
    } | ConvertTo-Json | Set-Content -Path $ResolvedOutPath -Encoding UTF8
}

$mode = if ($ForCleanup) { "CLEANUP" } else { "RUN" }
Write-Output ("PREFLIGHT OK [{0}] env={1} ctx={2} project={3} auth={4} pg=127.0.0.1:{5} redis=127.0.0.1:{6} mq=127.0.0.1:{7} jwks={8} gw={9} ai={10}" -f `
    $mode, $homecareEnv, $dockerCtx, $composeProject, $authMode, $ports.E2E_POSTGRES_PORT, $ports.E2E_REDIS_PORT, $ports.E2E_RABBITMQ_PORT, $resolvedJwksUrl, $resolvedGatewayUrl, $resolvedAiUrl)
exit 0
