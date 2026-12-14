param(
    [string]$EnvFile = "",
    [switch]$ForCleanup
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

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

$e2eDir = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $candidate = Join-Path $e2eDir ".env.e2e"
    if (Test-Path $candidate) {
        $EnvFile = $candidate
    } else {
        $EnvFile = Join-Path $e2eDir ".env.e2e.example"
    }
}

$fileValues = Read-EnvFile $EnvFile

$homecareEnv = (Get-EffectiveValue $fileValues "HOMECARE_ENV" "").ToUpperInvariant()
$composeProject = Get-EffectiveValue $fileValues "E2E_COMPOSE_PROJECT" ""
$pgPort = Get-EffectiveValue $fileValues "E2E_POSTGRES_PORT" ""
$redisPort = Get-EffectiveValue $fileValues "E2E_REDIS_PORT" ""
$mqPort = Get-EffectiveValue $fileValues "E2E_RABBITMQ_PORT" ""
$gwPort = Get-EffectiveValue $fileValues "E2E_GATEWAY_PORT" ""
$vnpayUrl = Get-EffectiveValue $fileValues "E2E_VNPAY_PAY_URL" "https://sandbox.vnpayment.vn/paymentv2/vpcpay.html"
$supabaseUrl = Get-EffectiveValue $fileValues "E2E_SUPABASE_URL" ""

$errors = New-Object System.Collections.Generic.List[string]

if ($homecareEnv -ne "E2E") {
    $errors.Add("Refused: HOMECARE_ENV must resolve to 'E2E' (resolved: '$homecareEnv'). Never run E2E or cleanup against DEV/DEMO/STAGING/PROD.")
}
if ($composeProject -ne "homecare-e2e") {
    $errors.Add("Refused: E2E_COMPOSE_PROJECT must resolve to 'homecare-e2e' (resolved: '$composeProject').")
}
if ($pgPort -eq "5432" -or [string]::IsNullOrWhiteSpace($pgPort)) {
    $errors.Add("Refused: E2E_POSTGRES_PORT cannot be empty or DEV default 5432 (resolved: '$pgPort').")
}
if ($redisPort -eq "6379" -or [string]::IsNullOrWhiteSpace($redisPort)) {
    $errors.Add("Refused: E2E_REDIS_PORT cannot be empty or DEV default 6379 (resolved: '$redisPort').")
}
if ($mqPort -eq "5672" -or [string]::IsNullOrWhiteSpace($mqPort)) {
    $errors.Add("Refused: E2E_RABBITMQ_PORT cannot be empty or DEV default 5672 (resolved: '$mqPort').")
}
if ($gwPort -eq "8080" -or [string]::IsNullOrWhiteSpace($gwPort)) {
    $errors.Add("Refused: E2E_GATEWAY_PORT cannot be empty or DEV default 8080 (resolved: '$gwPort').")
}
if ($vnpayUrl -notmatch "sandbox\.vnpayment\.vn") {
    $errors.Add("Refused: VNPAY URL must target sandbox.vnpayment.vn (resolved: '$vnpayUrl').")
}
if ($supabaseUrl -match "(prod|production|demo)") {
    $errors.Add("Refused: E2E_SUPABASE_URL appears to target a non-E2E environment ('$supabaseUrl').")
}

if ($errors.Count -gt 0) {
    foreach ($err in $errors) {
        Write-Error $err
    }
    exit 1
}

$mode = if ($ForCleanup) { "CLEANUP" } else { "RUN" }
Write-Output ("PREFLIGHT OK [{0}] env={1} project={2} pg=localhost:{3} redis=localhost:{4} mq=localhost:{5} gateway=http://localhost:{6}" -f `
    $mode, $homecareEnv, $composeProject, $pgPort, $redisPort, $mqPort, $gwPort)
exit 0
