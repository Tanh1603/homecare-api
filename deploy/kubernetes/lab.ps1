param([ValidateSet('bootstrap','start','stop','verify','restore','destroy','apply')][string]$Action='verify',
      [string]$Backup, [string]$Manifest, [switch]$ConfirmDelete)
$ErrorActionPreference='Stop'
function Invoke-Checked {
    $exe=$args[0]
    $rest=@($args | Select-Object -Skip 1)
    & $exe @rest
    if ($LASTEXITCODE) { throw "$exe exited $LASTEXITCODE" }
}
function Invoke-Lab { Invoke-Checked kubectl --context k3d-homecare @args }
function Invoke-Manifest($File) {
    Invoke-Lab apply --dry-run=server -f $File
    Invoke-Lab apply -f $File
}
$dbs='household','provider','booking','commerce','review','notification','media'
switch ($Action) {
    start { Invoke-Checked k3d cluster start homecare }
    stop { Invoke-Checked k3d cluster stop homecare }
    destroy {
        if (!$ConfirmDelete) { throw 'Cluster data will be lost. Pass -ConfirmDelete.' }
        Invoke-Checked k3d cluster delete homecare
    }
    apply { Invoke-Manifest $Manifest }
    bootstrap {
        $clusters=Invoke-Checked k3d cluster list -o json | ConvertFrom-Json
        if ('homecare' -notin $clusters.name) {
            Invoke-Checked k3d cluster create homecare --servers 1 --agents 0 -p '127.0.0.1:18080:80@loadbalancer' --wait --kubeconfig-switch-context=false
        }
        Invoke-Manifest "$PSScriptRoot/namespaces.yaml"
        $exists=Invoke-Lab -n homecare-infra get secret lab-auth --ignore-not-found -o name
        if (!$exists) {
            $password=[guid]::NewGuid().ToString('N')
            Invoke-Lab -n homecare-infra create secret generic lab-auth "--from-literal=password=$password"
        }
        Invoke-Manifest "$PSScriptRoot/infra.yaml"
        Invoke-Lab -n homecare-infra rollout status statefulset/postgres --timeout=180s
        foreach ($name in $dbs) {
            $db=$name+'_db'
            $found=Invoke-Lab -n homecare-infra exec postgres-0 '--' psql -U postgres -Atc "SELECT 1 FROM pg_database WHERE datname='$db'"
            if ($found -ne '1') { Invoke-Lab -n homecare-infra exec postgres-0 '--' createdb -U postgres $db }
        }
        & "$PSScriptRoot/lab.ps1" verify
    }
    verify {
        foreach ($name in 'postgres','redis','rabbitmq') {
            Invoke-Lab -n homecare-infra rollout status "statefulset/$name" --timeout=240s
        }
        Invoke-Lab -n homecare-infra exec postgres-0 '--' psql -U postgres -lqt
        Invoke-Lab -n homecare-infra exec redis-0 '--' redis-cli ping
        Invoke-Lab -n homecare-infra exec rabbitmq-0 '--' rabbitmq-diagnostics -q ping
    }
    restore {
        Push-Location $Backup
        try {
            $meta=Get-Content backup-manifest.json -Raw | ConvertFrom-Json
            foreach ($name in $dbs) {
                $db=$name+'_db'
                if ((Get-FileHash "$db.dump").Hash -ne $meta.databases.$db.sha256) { throw "Checksum mismatch $db" }
                $used=Invoke-Lab -n homecare-infra exec postgres-0 '--' psql -U postgres -d $db -Atc "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')"
                if ($used -ne '0') { throw "$db is not empty" }
            }
            foreach ($name in $dbs) {
                $db=$name+'_db'
                Invoke-Lab -n homecare-infra cp "$db.dump" postgres-0:/tmp/input.dump
                try {
                    Invoke-Lab -n homecare-infra exec postgres-0 '--' pg_restore -U postgres -d $db --no-owner --no-acl --single-transaction /tmp/input.dump
                } finally { Invoke-Lab -n homecare-infra exec postgres-0 '--' rm -f /tmp/input.dump }
            }
        } finally { Pop-Location }
    }
}
