# Phase 2 — Azure Deployment Readiness & Capacity Audit (S09–S16, S22)

- **Branch:** `feat/kubernetes-runtime-scaling` (PR #59)
- **Target VM:** `vm-homecare-dev` (`Standard_B4as_v2` — **4 vCPU, 16 GiB RAM, 64 GiB Standard SSD**, `eastasia`)
- **Primary Deployment Target:** Docker Compose on Azure VM (`deploy-azure.yml`)
- **Primary Observability Platform:** **Grafana Cloud** via single lightweight `grafana/alloy:v1.10.2` collector ([azure-grafana-cloud.md](./azure-grafana-cloud.md))
- **External Managed Services:** Neon PostgreSQL (7 API DBs + 1 AI DB), Aiven Redis/Valkey (TLS), CloudAMQP RabbitMQ (AMQPS), Supabase Auth & Storage, VNPAY Sandbox, Azure Key Vault.

---

## Verification Status Matrix

| Area | Status | Notes |
|---|---|---|
| Phase 1 Local K8s Scaling (S03–S07, S21) | **Runtime verified** | Local `k3d-homecare` & Docker Compose benchmarks ([phase1-kubernetes-scaling-report.md](./performance/phase1-kubernetes-scaling-report.md)) |
| S09 VM Audit (`vm-audit.sh`) | **Implemented & Offline validated** | `bash -n` passed; **Requires live Azure verification** on `vm-homecare-dev` |
| S10 & S11 Azure Feature Flags / Cache / Quota / Resilience | **Implemented & Offline validated** | `docker compose config -q` + IaC guards passed; **Requires live Azure verification** |
| S12 Grafana Cloud via Alloy (`compose.monitoring.azure.yml` + `alloy/config.alloy`) | **Implemented & Offline validated** | `grafana/alloy:v1.10.2 validate` + `docker compose config -q` + mocked runtime tests passed; **Requires manual Grafana Cloud configuration** & live Azure verification |
| S13 Neon PostgreSQL Connection Budget | **Implemented & Offline validated** | Enforced by automated test (`22` steady `<= 25`); **Requires live Azure verification** |
| S22 Safe Backup & Isolated Restore (`verify-backup-restore.sh`) | **Implemented & Offline validated** | 6 mocked bash tests (`--network none` disposable container, external destinations rejected); **Requires live Azure verification** |
| S14–S16 Kubernetes Azure (`overlays/prod` + `deploy-kubernetes-azure.yml`) | **Implemented & Offline validated (`NOT_CONFIGURED` for live Azure)** | `kubectl kustomize overlays/prod` validated; live mutation fail-closed until `AZURE_K8S_ENABLED=true`, kubeconfig, cluster identity & RBAC are configured |

---

## S09 — VM CPU, RAM & Disk Capacity Audit

Runbook script: [vm-audit.sh](../../deploy/azure/vm-audit.sh) (read-only; exits non-zero if root disk ≥ 85% or RAM ≥ 85%).

| Component | Containers | Memory Limit | Notes |
|---|---:|---:|---|
| `homecare-api-azure` (`compose.azure.yml`) | 10 | **6,528 MiB** (`6.38 GiB`) | Discovery `512M`, Household `768M`, Provider `768M`, Booking `1024M`, Commerce `1024M`, Review `512M`, Notification `512M`, Media `512M`, Gateway `768M`, Caddy `128M` |
| `homecare-ai-azure` (external sibling repo) | 2 | **~2,048 MiB** (`2.00 GiB`) | `ai-api` + `ai-worker` on shared `homecare-network` |
| Opt-in Grafana Alloy (`compose.monitoring.azure.yml`) | 1 | **256 MiB** (`0.25 GiB`) | Single `grafana/alloy:v1.10.2` container (`0.35 vCPU`), forwards to Grafana Cloud (replaces self-hosted Prometheus/Grafana/cAdvisor on VM) |
| **Total Configured Ceiling** | **13** | **8,832 MiB (`8.63 GiB`)** | **54% of 16 GiB RAM**, leaving `~7.37 GiB` for Linux OS, page cache, and rolling container recreate |
| **OS Disk Budget (64 GiB SSD)** | — | **~16–22 GiB typical** | Docker json-file log rotation capped at `3 × 10 MB = 30 MB/container` (`cloud-init.yml`); Alloy WAL bounded on persistent volume |

---

## S10 & S11 — Azure Feature Flags, Caching, Rate Limiting & Resilience

Synchronized across [compose.azure.yml](../../deploy/azure/compose.azure.yml), [.env.example](../../deploy/azure/.env.example), [healthcheck.sh](../../deploy/azure/healthcheck.sh), and [overlays/prod/kustomization.yaml](../../deploy/kubernetes/overlays/prod/kustomization.yaml):

| Flag / Setting | Service | Azure Default | Purpose |
|---|---|---|---|
| `HOMECARE_CACHE_CATEGORIES` / `HOMECARE_CACHE_TTL` | `provider-service` | `true` / `PT5M` | Redis catalog category cache (isolated from pricing, inventory, auth, booking) |
| `HOMECARE_QUOTA_ENABLED` | `gateway` | `true` | Redis-backed distributed API rate limiting (fail-closed `503` on Redis outage; set `false` only during capacity benchmarks) |
| `SPRING_PROFILES_ACTIVE` (`GATEWAY_SPRING_PROFILES`) | `gateway` | `resilience` | Activates Gateway Resilience4j circuit breakers (`application-resilience.yml`) |
| `MANAGEMENT_SERVER_PORT` | All 9 Java services | `9091` | Internal-only actuator/Prometheus port (never exposed publicly through Caddy; consistent across Compose healthchecks, `healthcheck.sh`, and Alloy scrape targets) |
| `HOMECARE_OBSERVABILITY_METRICS_PUBLIC` | All 9 Java services | `false` | Restricts `/actuator/prometheus` to internal `homecare-network` |
| `OTEL_ENABLED` / `OTEL_METRICS_EXPORTER` | All 9 Java services | `false` / `none` | Opt-in OTLP traces (`10%` sampling) to `http://alloy:4318`; OTLP metrics always disabled to prevent duplicating Prometheus scrape; logs disabled (`none`) until redaction verified |

> **Cross-repo Read-Only Finding (`homecare-ai-agent`):** `homecare-ai-agent/deploy/azure/healthcheck.sh` (line 48) runs a non-blocking cross-stack probe against `http://gateway:8080/actuator/health`. After moving Gateway Actuator to internal port `9091`, that probe will log a non-blocking `[WARN]` while keeping the AI stack healthy. Update it to `http://gateway:9091/actuator/health` in a follow-up `homecare-ai-agent` PR (not modified here).

---

## S12 — Grafana Cloud Observability (Azure VM)

See full step-by-step guide in [azure-grafana-cloud.md](./azure-grafana-cloud.md).
- **Single container:** `grafana/alloy:v1.10.2` (`256 MiB` RAM, `0.35 vCPU`, zero public ports, non-privileged, no Docker socket).
- **Secret isolation:** `deploy.sh` writes `GRAFANA_CLOUD_ACCESS_POLICY_TOKEN` atomically to `.secrets/grafana_cloud_token` (`chmod 600`) and mounts it read-only into Alloy only; backend Java containers never receive Grafana credentials.
- **Fault isolation:** Transient Grafana Cloud unavailability never blocks core API startup or traffic serving.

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

## S22 — Safe Backup & Isolated Recovery Verification

Script: [verify-backup-restore.sh](../../deploy/azure/verify-backup-restore.sh)
- **Backup-only (default):** Dumps all 7 Neon databases via `pg_dump --format=custom --no-owner --no-acl`, generates SHA-256 `backup-manifest.json`, and validates non-empty TOC via `pg_restore --list`.
- **Fail-closed destination guard:** Rejects `HOMECARE_VERIFY_RESTORE_DB_URL` before running any command — arbitrary external restore targets (Neon, Supabase, Azure DEV, production) are strictly forbidden.
- **Opt-in isolated restore drill (`HOMECARE_ISOLATED_RESTORE_DRILL=true`):** Spawns a disposable `postgres:17-alpine` container with `--network none` and zero published ports, verifies `NetworkMode=none`, restores into a generated database, asserts user table count > 0, and always removes only the container created by the current run on EXIT/RETURN.

---

## S14, S15 & S16 — Kubernetes Azure (`NOT_CONFIGURED` for Live Deployment)

- **Offline Kustomize (`overlays/prod`):** Ready and validated (`ghcr-pull-secret` on all 8 Deployments, Key Vault-synced `homecare-app-secrets`, TLS Ingress `homecare-api-tls`, HPA `min: 2, max: 3`).
- **Live Azure K8s status:** **`NOT_CONFIGURED`**. `.github/workflows/deploy-kubernetes-azure.yml` defaults to `dry_run: true`, requires manual `workflow_dispatch`, and fails closed unless `AZURE_K8S_ENABLED=true`, `AZURE_KUBECONFIG_B64`, `AZURE_KUBE_CONTEXT`, `AZURE_KUBE_CLUSTER_SERVER`, and `kubectl auth can-i` RBAC checks all pass.
