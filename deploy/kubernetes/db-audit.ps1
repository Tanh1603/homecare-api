param([switch]$CompareBookingPlan)
$ErrorActionPreference='Stop'
function Invoke-LocalSql($Database,$Sql) {
    $Sql | kubectl --context k3d-homecare -n homecare-infra exec -i postgres-0 -- psql -X -v ON_ERROR_STOP=1 -U postgres -d $Database
    if ($LASTEXITCODE) { throw "Failed to inspect $Database" }
}
Invoke-LocalSql postgres @'
SELECT current_setting('max_connections') AS max_connections,
       current_setting('superuser_reserved_connections') AS reserved,
       count(*) FILTER (WHERE backend_type = 'client backend') AS clients
FROM pg_stat_activity;
'@
foreach ($svc in 'household','provider','booking','commerce','review','notification','media') {
    Write-Output "== $svc =="
    Invoke-LocalSql "${svc}_db" @'
BEGIN READ ONLY;
SELECT relname, n_live_tup, seq_scan, idx_scan, n_dead_tup
FROM pg_stat_user_tables ORDER BY seq_tup_read DESC LIMIT 15;
SELECT tablename,indexname,indexdef FROM pg_indexes WHERE schemaname='public' ORDER BY tablename,indexname;
ROLLBACK;
'@
}
if ($CompareBookingPlan) {
    Invoke-LocalSql booking_db (Get-Content -Raw "$PSScriptRoot/booking-plan.sql")
}
