# Local Kubernetes lab
Use Docker Desktop Linux containers, k3d, kubectl and PowerShell 7. Run from deploy/kubernetes. Reserve the cluster name homecare for disposable local data. Never supply cloud credentials. Use trusted sanitized dumps only.

1. Run `./lab.ps1 bootstrap` then `./lab.ps1 verify`.
2. Optionally run `./lab.ps1 restore -Backup C:/backups/local` before the first deployment. Requires backup-manifest.json plus seven matching .dump files and empty databases. Transactions are per database. On partial failure use a fresh lab after preserving needed data.
3. Use `./lab.ps1 stop` and `./lab.ps1 start` to retain volumes. Destroy requires explicit -ConfirmDelete and discards volumes.
4. Run `python validate.py` with PyYAML. Apply additionally performs server dry-run.

## Workloads
Run `./deploy.ps1 -Tag lab-001 -Build` from this folder. Change tag for every rebuild. Omit -Build only for existing GHCR tags. Verify `curl.exe -i http://127.0.0.1:18080/api/v1/service-categories`. The generator emits a Kubernetes List so service addresses and probes have one source. Management port 9091 is not routed through Traefik. K3s network policy enforcement is required. Verify egress denial before testing. DB and broker use disposable lab credentials. No hosted auth, FCM, payment or storage. Authenticated tests require a local issuer at auth.homecare-infra and matching fixture subjects. Public probes can run separately. AI stays disabled unless a local adapter is supplied.

## Metrics
Install Helm then run `./monitoring.ps1`. Run `kubectl --context k3d-homecare -n monitoring port-forward svc/lab-grafana 3001:80`. Get admin credentials locally from the generated lab-grafana Secret. Verify scrape targets before interpreting graphs. Redis and RabbitMQ dashboards require respective exporters. Alertmanager has no external receiver by default. Keep metrics private. Use the same monitoring settings for comparison runs.

## Cache experiment
Set HOMECARE_CACHE_CATEGORIES=true and HOMECARE_CACHE_TTL=PT5M on provider-service only. Compare repeated GET /api/v1/service-categories and inspect homecare.category.cache. Edit a category through admin and check the next read after commit. On Redis invalidation failure stale catalog entries may persist until TTL. Use isolated lab Redis. No price, inventory, authorization or booking decisions use this cache. Reset the flag for the baseline.

## Database baseline
Run ./db-audit.ps1 against the lab. Check existing index definitions before ./db-audit.ps1 -CompareBookingPlan with nonempty bookings and no other test traffic. This compares the open booking predicate with two temporary candidate indexes in a rolled-back transaction. Index builds can block writes. Repeat on representative data and compare buffers, latency, statement counts and write overhead before proposing any persistent migration. Pool ceilings mirror Azure defaults (22 connections at 1 replica, 48 at 3 each for Provider/Booking/Commerce). Reserve additional capacity for rolling surge, migration and admin sessions.

## Gateway quota experiment
Set HOMECARE_QUOTA_ENABLED=true on gateway-service only. Override tokens per minute via HOMECARE_QUOTA_LIMITS_CATALOG etc. Capacity equals one minute of tokens. Redis failures return 503 for limited routes. Anonymous clients behind Traefik share the peer IP. Do not trust arbitrary forwarding headers. Set catalog to 2 and call GET /api/v1/service-categories three times through two Pods. Expect 429 with Retry-After on request three. Repeat with independent authenticated subjects. Disable during baseline.

## Dependency failure experiment
Set HC_BREAKERS: "true" in local.yaml.in and redeploy with a fresh local build. The renderer copies the actual route list, excluding AI streaming and the mixed payment route from added breakers. No retries or fabricated success. With HPA off, scale provider-service to zero temporarily in k3d-homecare only. Issue ten category requests, check unrelated reads, restore one provider replica even if assertions fail, wait for readiness and at least 30 seconds then send three probes. Record actual statuses and recovery time. These are HTTP route limits only. They do not set gRPC deadlines.
