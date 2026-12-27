# Local Kubernetes lab
Use Docker Desktop Linux containers, k3d, kubectl and PowerShell 7. Run from deploy/kubernetes. Reserve the cluster name homecare for disposable local data. Never supply cloud credentials. Use trusted sanitized dumps only.

1. Run `./lab.ps1 bootstrap` then `./lab.ps1 verify`.
2. Optionally run `./lab.ps1 restore -Backup C:/backups/local` before the first deployment. Requires backup-manifest.json plus seven matching .dump files and empty databases. Transactions are per database. On partial failure use a fresh lab after preserving needed data.
3. Use `./lab.ps1 stop` and `./lab.ps1 start` to retain volumes. Destroy requires explicit -ConfirmDelete and discards volumes.
4. Run `python validate.py` with PyYAML. Apply additionally performs server dry-run.

## Workloads
Run `./deploy.ps1 -Tag lab-001 -Build` from this folder. Change tag for every rebuild. Omit -Build only for existing GHCR tags. Verify `curl.exe -i http://127.0.0.1:18080/api/v1/service-categories`. The generator emits a Kubernetes List so service addresses and probes have one source. Management port 9091 is not routed through Traefik. K3s network policy enforcement is required. Verify egress denial before testing. DB and broker use disposable lab credentials. No hosted auth, FCM, payment or storage. Authenticated tests require a local issuer at auth.homecare-infra and matching fixture subjects. Public probes can run separately. AI stays disabled unless a local adapter is supplied.

## Metrics
Install Helm then run `./monitoring.ps1`. Run `kubectl --context k3d-homecare -n monitoring port-forward svc/lab-grafana 3001:80`. Get admin credentials locally from the generated lab-grafana Secret. Verify scrape targets before interpreting graphs. Check the lab-infrastructure PodMonitor for Redis exporter and RabbitMQ plugin targets. Alertmanager has no external receiver by default. Keep metrics private. Use the same monitoring settings for comparison runs.

## Cache experiment
Set HOMECARE_CACHE_CATEGORIES=true and HOMECARE_CACHE_TTL=PT5M on provider-service only. Compare repeated GET /api/v1/service-categories and inspect homecare.category.cache. Edit a category through admin and check the next read after commit. On Redis invalidation failure stale catalog entries may persist until TTL. Use isolated lab Redis. No price, inventory, authorization or booking decisions use this cache. Reset the flag for the baseline.

## Database baseline
Run ./db-audit.ps1 against the lab. Check existing index definitions before ./db-audit.ps1 -CompareBookingPlan with nonempty bookings and no other test traffic. This compares the open booking predicate with two temporary candidate indexes in a rolled-back transaction. Index builds can block writes. Repeat on representative data and compare buffers, latency, statement counts and write overhead before proposing any persistent migration. Pool ceilings mirror Azure defaults (22 connections at 1 replica, 48 at 3 each for Provider/Booking/Commerce). Reserve additional capacity for rolling surge, migration and admin sessions.

## Gateway quota experiment
Set HOMECARE_QUOTA_ENABLED=true on gateway-service only. Override tokens per minute via HOMECARE_QUOTA_LIMITS_CATALOG etc. Capacity equals one minute of tokens. Redis failures return 503 for limited routes. Anonymous clients behind Traefik share the peer IP. Do not trust arbitrary forwarding headers. Set catalog to 2 and call GET /api/v1/service-categories three times through two Pods. Expect 429 with Retry-After on request three. Repeat with independent authenticated subjects. Disable during baseline.

## Dependency failure experiment
Set HC_BREAKERS: "true" in local.yaml.in and redeploy with a fresh local build. The renderer copies the actual route list, excluding AI streaming and the mixed payment route from added breakers. No retries or fabricated success. With HPA off, scale provider-service to zero temporarily in k3d-homecare only. Issue ten category requests, check unrelated reads, restore one provider replica even if assertions fail, wait for readiness and at least 30 seconds then send three probes. Record actual statuses and recovery time. These are HTTP route limits only. They do not set gRPC deadlines.

## HPA and recovery
K3s normally bundles Metrics Server. Wait until ./scale.ps1 -Action observe returns pod CPU. Run ./scale.ps1 -Action enable then run the autoscaling k6 case in a second terminal. Watch kubectl --context k3d-homecare -n homecare get hpa -w. Compare per-pod traffic. CPU target is 70% of 200m. Check pending pods and CPU saturation on the host before interpreting results. Disable with ./scale.ps1 -Action disable. During the recovery case, ./scale.ps1 -Action recovery deletes one lab gateway pod. Record elapsed time separately from externally observed outages.

### Before using -WorkersVerified
Default experiment is gateway only. This switch acknowledges manual verification, it does not implement locking. Do not enable replicas of business services until PostgreSQL and broker tests pass for the specific build. Test overlapping rollouts too.

- Booking: race WarrantyClaimSlaWorker, acceptance and assignment sweeps on the same expired rows. Check generations, recovery operations and outbox deduplication.
- Commerce: race UnpaidOrderExpiryJob with successful payment. Check one inventory release, no reversal of paid orders and replay-safe settlement.
- Provider: verify assignment reservation under concurrency and organization outbox claim ownership. Recheck RPC load distribution across persistent connections.
- Keep Household MaintenanceReminderWorker, MediaCleanupWorker and ReviewOutboxRelayWorker single replica pending reminder, cleanup and publisher confirmation replay tests. Audit all other @Scheduled methods, consumers, ACK/return handling and DB locks before widening scope.

## Optional traces and logs
Run monitoring.ps1 then telemetry.ps1. Set HC_TRACING: "true" in local.yaml.in and rebuild with deploy.ps1 -Build and a NEW local tag. Do not enable with uninstrumented GHCR images. Verify with a catalog call then inspect Grafana Explore for Loki {namespace="homecare"} and Tempo service gateway-service. Check trace_id correlation through HTTP, gRPC and async handoffs separately. The agent only covers supported libraries. Correlation across custom broker headers needs verification. Alloy drops lines matching common credential names, not arbitrary personal data. Use synthetic records only and keep dashboards private. Storage is ephemeral. Remove the flag and rebuild with another fresh tag for a baseline.

## Offline authentication for final runs
After bootstrap and before workloads, run ./auth.ps1 in the disposable cluster to reuse e2e/scripts/e2e_jwks_server.py. This issuer exists only for local integration tests. No external Ingress, no real Supabase or hosted keys. For fixture setup use kubectl --context k3d-homecare -n homecare-infra port-forward svc/auth 18090:8000 on loopback only. Stop forwarding before load. Tokens are invalid after issuer replacement. Use fresh synthetic subjects from the local dataset. This does not provide Supabase storage or the mobile sign-in UI.

## Local k3d against cloud infra (`overlays/prod`)
Reuse `overlays/prod` directly with published GHCR `sha-*` images instead of creating a separate overlay. **Stop/Deallocate the Azure DEV VM first** so it does not compete with local k3d on the shared CloudAMQP queues.

1. Create a k3d cluster without binding host port `18080` to Traefik (keeps `overlays/prod` Azure TLS Ingress intact and avoids `Host` mismatch on loopback):
   ```powershell
   k3d cluster create homecare --servers 1 --agents 0 --wait --kubeconfig-switch-context=false
   ```
2. Create namespace `homecare`, load `deploy/azure/.env` into `homecare-app-secrets`, and create `ghcr-pull-secret`:
   ```powershell
   kubectl --context k3d-homecare create namespace homecare --dry-run=client -o yaml | kubectl --context k3d-homecare apply -f -
   kubectl --context k3d-homecare -n homecare create secret generic homecare-app-secrets --from-env-file=deploy/azure/.env --dry-run=client -o yaml | kubectl --context k3d-homecare apply -f -
   kubectl --context k3d-homecare -n homecare create secret docker-registry ghcr-pull-secret --docker-server=ghcr.io --docker-username=<GHCR_USERNAME> --docker-password=<GHCR_READ_TOKEN> --dry-run=client -o yaml | kubectl --context k3d-homecare apply -f -
   ```
3. Apply `overlays/prod` with a pinned GHCR tag:
   ```powershell
   .\deploy\kubernetes\apply-kustomize.ps1 -Overlay prod -Tag sha-<12-hex> -KubeContext k3d-homecare
   ```
4. Expose Gateway on local HTTP port `18080` (for Web/Mobile local or `ngrok http 18080`):
   ```powershell
   kubectl --context k3d-homecare -n homecare port-forward svc/gateway-service 18080:8080
   ```
   Verify with `curl.exe -i http://127.0.0.1:18080/api/v1/service-categories`.
5. (Optional) Forward metrics/OTLP to Grafana Cloud with a single lightweight Alloy pod (`<= 256Mi`, `environment=k3d-dev`, reuses `homecare-app-secrets` directly):
   ```powershell
   kubectl --context k3d-homecare apply -f deploy/kubernetes/observability/grafana-cloud-alloy.yaml
   ```
