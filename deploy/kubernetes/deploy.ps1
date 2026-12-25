param([Parameter(Mandatory)][string]$Tag, [switch]$Build)
$ErrorActionPreference='Stop'
function Run {
    $cmd=$args[0]
    $params=@($args | Select-Object -Skip 1)
    & $cmd @params
    if ($LASTEXITCODE) { throw "$cmd failed" }
}
function K { Run kubectl --context k3d-homecare -n homecare @args }
$manifest=Run python "$PSScriptRoot/render.py" $Tag
if ($Build) {
    $repoRoot = (Resolve-Path "$PSScriptRoot/../..").Path
    $gradlew = if ($IsWindows -or $env:OS -eq 'Windows_NT') { "$repoRoot/gradlew.bat" } else { "$repoRoot/gradlew" }
    Push-Location $repoRoot
    try { Run $gradlew bootJar --no-daemon --max-workers=2 -x test } finally { Pop-Location }
    foreach ($svc in ($manifest | ConvertFrom-Json).items) {
        if ($svc.kind -ne 'Deployment') { continue }
        $image=$svc.spec.template.spec.containers[0].image
        Run docker build --build-arg "SERVICE=$($svc.metadata.name)" -t $image "$PSScriptRoot/../.."
        if ($svc.spec.template.spec.containers[0].env.name -contains 'OTEL_SERVICE_NAME') {
            Run docker build --build-arg "BASE=$image" -t $image -f "$PSScriptRoot/Dockerfile.tracing" $PSScriptRoot
        }
        Run k3d image import -c homecare $image
    }
}
& "$PSScriptRoot/lab.ps1" apply -Manifest "$PSScriptRoot/network.yaml"
if (!(K get secret lab-app --ignore-not-found -o name)) {
    $encoded=Run kubectl --context k3d-homecare -n homecare-infra get secret lab-auth -o 'jsonpath={.data.password}'
    $pwdValue=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($encoded))
    $values=@("DB_PASSWORD=$pwdValue","REDIS_URL=redis://:$pwdValue@redis.homecare-infra:6379",
        "RABBITMQ_URL=amqp://lab:$pwdValue@rabbitmq.homecare-infra:5672")
    foreach ($key in 'INTERNAL_GATEWAY_SECRET','INTERNAL_WORKLOAD_TOKEN','VNPAY_HASH_SECRET','SUPABASE_SECRET_KEY') {
        $values+="$key=$([guid]::NewGuid().ToString('N'))"
    }
    $data=@{}
    foreach ($line in $values) {
        $key,$value=$line -split '=',2
        $data[$key]=$value
    }
    @{apiVersion='v1';kind='Secret';metadata=@{name='lab-app'};stringData=$data} |
        ConvertTo-Json -Compress | kubectl --context k3d-homecare -n homecare create -f -
    if ($LASTEXITCODE) { throw 'Secret creation failed' }
}
foreach ($mode in 'server','none') {
    $manifest | kubectl --context k3d-homecare apply "--dry-run=$mode" -f -
    if ($LASTEXITCODE) { throw 'Invalid deployment' }
}
K rollout status deployment --timeout=300s
