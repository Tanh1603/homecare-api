# Phase 2 — Azure Deployment Readiness & Capacity Audit (S09–S16, S22)

- **Branch:** `feat/kubernetes-runtime-scaling`
- **Target VM:** `vm-homecare-dev` (`Standard_B4as_v2` — **4 vCPU, 16 GiB RAM, 64 GiB Standard SSD**, `eastasia`)
- **External Managed Services:** Neon PostgreSQL (7 API DBs + 1 AI DB), Aiven Redis/Valkey (TLS), CloudAMQP RabbitMQ (AMQPS), Supabase Auth & Storage, VNPAY Sandbox, Azure Key Vault.
- **Verification Scope:** Offline IaC, script, Kustomize, and automated unit/regression verification (live Azure VM not started to preserve Azure for Students credits).

---

## S09 — VM CPU, RAM & Disk Capacity Audit

Runbook script: [vm-audit.sh](../../deploy/azure/vm-audit.sh) (read-only; exits non-zero if root disk ≥ 85% or RAM ≥ 85%).

| Component | Containers | Memory Limit | Notes |
|---|---:|---:|---|
| `homecare-api-azure` (`compose.azure.yml`) | 10 | **6,528 MiB** (`6.38 GiB`) | Discovery `512M`, Household `768M`, Provider `768M`, Booking `1024M`, Commerce `1024M`, Review `512M`, Notification `512M`, Media `512M`, Gateway `768M`, Caddy `128M` |
| `homecare-ai-azure` (external sibling repo) | 2 | **~2,048 MiB** (`2.00 GiB`) | `ai-api` + `ai-worker` on shared `homecare-network` |
| Opt-in Monitoring (`compose.monitoring.azure.yml`) | 3 | **768 MiB** (`0.75 GiB`) | Prometheus `384M` + Grafana `256M` + cAdvisor `128M` (opt-in only) |
| **Total Configured Ceiling** | **15** | **9,344 MiB (`9.13 GiB`)** | **57% of 16 GiB RAM**, leaving `~6.87 GiB` for Linux OS, page cache, and rolling container recreate |
| **OS Disk Budget (64 GiB SSD)** | — | **~18–24 GiB typical** | Docker json-file log rotation capped at `3 × 10 MB = 30 MB/container` (`cloud-init.yml`), Prometheus TSDB capped at `1 GB` / `72h` |

---

## S10 & S11 — Azure Feature Flags, Caching, Rate Limiting & Resilience

Synchronized across [compose.azure.yml](../../deploy/azure/compose.azure.yml), [.env.example](../../deploy/azure/.env.example), [healthcheck.sh](../../deploy/azure/healthcheck.sh), and [overlays/prod/kustomization.yaml](../../deploy/kubernetes/overlays/prod/kustomization.yaml):

| Flag / Setting | Service | Azure Default | Purpose |
|---|---|---|---|
| `HOMECARE_CACHE_CATEGORIES` / `HOMECARE_CACHE_TTL` | `provider-service` | `true` / `PT5M` | Redis catalog category cache (isolated from pricing, inventory, auth, booking) |
| `HOMECARE_QUOTA_ENABLED` | `gateway` | `true` | Redis-backed distributed API rate limiting (fail-closed `503` on Redis outage; set `false` only during capacity benchmarks) |
| `SPRING_PROFILES_ACTIVE` (`GATEWAY_SPRING_PROFILES`) | `gateway` | `resilience` | Activates Gateway Resilience4j circuit breakers (`application-resilience.yml`) |
| `MANAGEMENT_SERVER_PORT` | All 9 Java services | `9091` | Internal-only actuator/Prometheus port (never routed publicly through Caddy) |
| `HOMECARE_OBSERVABILITY_METRICS_PUBLIC` | All 9 Java services | `false` | Restricts `/actuator/prometheus` to internal network (`homecare-network`) |
| `OTEL_ENABLED` | All 9 Java services | `false` | Zero tracing overhead on DEV VM unless explicitly opted in |

---

## S12 — VM-Appropriate Lightweight Monitoring

Opt-in stack: [compose.monitoring.azure.yml](../../deploy/azure/compose.monitoring.azure.yml) + [prometheus.azure.yml](../../deploy/azure/prometheus.azure.yml).
- **Footprint:** `768 MiB` RAM / `0.75 vCPU` total (`Prometheus 384M`, `Grafana 256M`, `cAdvisor 128M`); **no** Tempo, Loki, or Alloy on DEV VM.
- **Security:** Bound strictly to `127.0.0.1:9090` and `127.0.0.1:3001` (zero public ports; access via SSH tunnel `ssh -L 3001:127.0.0.1:3001 homecare@<vm>`).
- **Disk safety:** Prometheus TSDB retention capped at `72h` and `1GB`.

---

## S13 — Neon PostgreSQL Connection Budget

Configured in `compose.azure.yml` & `.env.example` with `SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=0`, `IDLE_TIMEOUT=60000ms`, `MAX_LIFETIME=300000ms`:

| Database / Service | Max Pool (1 replica) | Rolling Deploy 2× Surge | Notes |
|---|---:|---:|---|
| `household_db` (`household-service`) | 3 | 6 | Moderate read/write |
| `provider_db` (`provider-service`) | 3 | 6 | Catalog cached (`HOMECARE_CACHE_CATEGORIES=true`) |
| `booking_db` (`booking-service`) | 5 | 10 | Transactional booking + outbox |
| `commerce_db` (`commerce-service`) | 5 | 10 | Transactional order/inventory + outbox |
| `review_db` (`review-service`) | 2 | 4 | Low-volume review writes |
| `notification_db` (`notification-service`) | 2 | 4 | Async event consumer |
| `media_db` (`media-service`) | 2 | 4 | Metadata + presigned URL |
| **API Total (7 DBs)** | **22** | **44** | Enforced by automated test in `deploy/azure/tests/test_deploy_scripts.py` (`<= 25` steady) |
| AI Agent + Flyway/Admin Reserve | 8 | 10 | `ai-api` + `ai-worker` + migrations/audit |
| **Grand Total Peak** | **30** | **54** | Safely under Neon default `max_connections` (`~100+` at `0.25–1 CU`) |

---

## S22 — Backup & Recovery Verification

Script: [verify-backup-restore.sh](../../deploy/azure/verify-backup-restore.sh)
- Reads DB credentials safely from `/opt/homecare/api/.env` without sourcing `.env` as Bash.
- Dumps all 7 Neon databases via `pg_dump --format=custom --no-owner --no-acl`.
- Emits `backup-manifest.json` with per-database SHA-256 checksums and non-zero TOC entry counts (`pg_restore --list`).
- Supports optional non-destructive restore drill (`HOMECARE_VERIFY_RESTORE_DB_URL=<disposable-db>`) using `--single-transaction` without ever touching live databases.

---

## S14, S15 & S16 — Kubernetes Azure Prod Overlay, GHCR/Key Vault & CI/CD Rollback

- **S14 & S15 ([overlays/prod/kustomization.yaml](../../deploy/kubernetes/overlays/prod/kustomization.yaml)):** Single-source Kustomize overlay extending `base/` with Azure flags (`HOMECARE_QUOTA_ENABLED=true`, `HOMECARE_CACHE_CATEGORIES=true`, `SPRING_PROFILES_ACTIVE=resilience`), VM-sized Gateway HPA (`minReplicas: 2`, `maxReplicas: 3`), private GHCR `imagePullSecrets: [{name: ghcr-pull-secret}]`, Key Vault-synced `homecare-app-secrets`, and TLS Ingress (`homecare-api-tls`).
- **S16 ([deploy-kubernetes-azure.yml](../../.github/workflows/deploy-kubernetes-azure.yml) & [apply-kustomize.ps1](../../deploy/kubernetes/apply-kustomize.ps1)):** Manual `workflow_dispatch` with default `dry_run: true`, immutable `sha-*` tag enforcement, Azure OIDC → Key Vault secret sync → K8s `Secret`, rollout verification, automatic `kubectl rollout undo` on failure, and explicit `action: rollback`.
