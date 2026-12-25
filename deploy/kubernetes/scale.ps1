param([ValidateSet('gateway','booking','provider','commerce')][string]$Service='gateway',
      [ValidateSet('enable','disable','observe','recovery')][string]$Action='observe',
      [switch]$WorkersVerified)
$ErrorActionPreference='Stop'
function Invoke-Cluster {
    kubectl --context k3d-homecare -n homecare @args
    if ($LASTEXITCODE) { throw "kubectl failed" }
}
$name="$Service-service"
switch ($Action) {
    enable {
        if ($Service -ne 'gateway' -and !$WorkersVerified) {
            throw 'Business service HPA blocked: verify distributed locking/idempotency for scheduled workers (UnpaidOrderExpiryJob, WarrantyClaimSlaWorker, MaintenanceReminderWorker, MediaCleanupWorker, ReviewOutboxRelayWorker, ScheduleMaterializationWorker, CredentialExpiryWorker, OrganizationOutboxRelayWorker) before passing -WorkersVerified'
        }
        Invoke-Cluster top pod -l "app=$name"
        $spec=(Get-Content "$PSScriptRoot/hpa.yaml" -Raw).Replace('gateway-service',$name)
        foreach ($mode in 'server','none') {
            $spec | kubectl --context k3d-homecare -n homecare apply "--dry-run=$mode" -f -
            if ($LASTEXITCODE) { throw 'HPA rejected' }
        }
    }
    disable {
        Invoke-Cluster delete hpa $name --ignore-not-found
        Invoke-Cluster scale deployment $name --replicas=1
    }
    observe {
        Invoke-Cluster get hpa
        Invoke-Cluster top pods
        Invoke-Cluster get pods -o wide
    }
    recovery {
        if ($Service -ne 'gateway') { throw 'Recovery test restricted to lab gateway' }
        $pods=(Invoke-Cluster get pods -l "app=$name" -o json | ConvertFrom-Json).items
        $selected=$pods | Where-Object { $_.status.phase -eq 'Running' } | Select-Object -First 1
        if (!$selected) { throw 'No gateway pod' }
        $watch=[Diagnostics.Stopwatch]::StartNew()
        Invoke-Cluster delete pod $selected.metadata.name --wait=true
        Invoke-Cluster rollout status deployment/$name --timeout=300s
        Write-Output "Elapsed including deletion and rollout check (ms): $($watch.ElapsedMilliseconds)"
    }
}
