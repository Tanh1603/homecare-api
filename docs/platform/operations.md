# HomeCare Platform Architecture & Operations Guide

## 1. Platform Architecture

```mermaid
flowchart TB
  Client["Web / Mobile / k6"] --> GW["API Gateway (:8080)\nRateLimitFilter + Resilience4j"]
  GW --> SVC["7 Spring Boot Microservices\n(Household, Provider+CategoryCache, Booking, Commerce, Review, Notification, Media)"]
  SVC --> PG[("PostgreSQL (7 DBs)")]
  SVC --> REDIS[("Redis")]
  SVC --> RMQ[("RabbitMQ + Prometheus :15692")]
  GW --> REDIS

  SVC -. "/actuator/prometheus" .-> PROM["Prometheus (:9090)"]
  PG -. "postgres-exporter" .-> PROM
  REDIS -. "redis-exporter" .-> PROM
  RMQ -. ":15692" .-> PROM
  PROM --> AM["Alertmanager (:9093)"]
  PROM --> GF["Grafana (:3001)\n9 Provisioned Dashboards"]

  GW -. "OTLP :4317/:4318" .-> ALLOY["Grafana Alloy\n(PII/Secret Drop)"]
  SVC -. "OTLP :4317/:4318" .-> ALLOY
  ALLOY --> TEMPO["Tempo (:3200)"]
  ALLOY --> LOKI["Loki (:3100)"]
  TEMPO --> GF
  LOKI --> GF
```

## 2. Local Developer Commands (Linux/macOS & Windows PowerShell)

| Goal | Bash (`./dev.sh`) | PowerShell (`.\dev.ps1`) |
| --- | --- | --- |
| Start local PostgreSQL, Redis, RabbitMQ | `./dev.sh infra` | `.\dev.ps1 infra` |
| Start 9 backend containers (requires `.env.dev`) | `./dev.sh app` | `.\dev.ps1 app -EnvFile .env.dev` |
| Start Prometheus, Grafana, Alertmanager, exporters | `./dev.sh monitoring` | `.\dev.ps1 monitoring` |
| Start Alloy, Loki, Tempo | `./dev.sh telemetry` | `.\dev.ps1 telemetry` |
| Start full observability (monitoring + telemetry) | `./dev.sh observability` | `.\dev.ps1 observability` |
| Start infra + app + observability | `./dev.sh full` | `.\dev.ps1 full -EnvFile .env.dev` |
| Check running services | `./dev.sh status` | `.\dev.ps1 status` |
| Stop containers (preserves volumes) | `./dev.sh stop` / `./dev.sh observability-stop` | `.\dev.ps1 stop` |
| Explicit destructive cleanup (removes volumes) | `docker compose ... down -v` | `.\dev.ps1 down -PurgeVolumes` |

## 3. Local Observability URLs (Bound to `127.0.0.1` Only)

| Service | Local URL | Notes |
| --- | --- | --- |
| Grafana | `http://127.0.0.1:3001` | Default user `admin`, password from `GRAFANA_ADMIN_PASSWORD` |
| Prometheus | `http://127.0.0.1:9090` | Scrapes services, Postgres, Redis, RabbitMQ; 9 alert rules loaded |
| Alertmanager | `http://127.0.0.1:9093` | Local `local-null` receiver (no external notifications) |
| Loki | `http://127.0.0.1:3100` | 24h retention; linked to Tempo via `trace_id` |
| Tempo | `http://127.0.0.1:3200` | 12h retention; linked to Loki via `tracesToLogsV2` |
| OTLP gRPC / HTTP (Alloy) | `127.0.0.1:4317` / `127.0.0.1:4318` | Redacts/drops tokens, passwords, and payment hashes |

## 4. Platform Feature Flags (All Backward-Compatible / Opt-In)

| Env Variable | Default | Purpose |
| --- | --- | --- |
| `HOMECARE_QUOTA_ENABLED` | `false` | Enables Gateway distributed Redis `RateLimitFilter` |
| `HOMECARE_CACHE_CATEGORIES` | `false` | Enables `provider-service` `CategoryCache` with TTL jitter & post-commit invalidation |
| `HOMECARE_OBSERVABILITY_METRICS_PUBLIC` | `false` | Permits `/actuator/prometheus` & health probes on Gateway (keep `false` on public Azure Caddy edge) |
| `SPRING_PROFILES_ACTIVE=resilience` | *(unset)* | Activates Resilience4j circuit breaker defaults & Gateway timeouts (`application-resilience.yml`) |

## 5. Kubernetes Reusable Kustomize Structure

- `deploy/kubernetes/base/` — `namespaces.yaml`, `gateway-hpa.yaml` (`autoscaling/v2`), `gateway-pdb.yaml`, `network-policies.yaml`.
- `deploy/kubernetes/overlays/local/` — local k3d configuration (`HOMECARE_ENV=dev`).
- `deploy/kubernetes/overlays/test/` — isolated test configuration (`HOMECARE_ENV=test`, quota + cache enabled).
- `deploy/kubernetes/overlays/prod/` — hardened production template (`HOMECARE_ENV=prod`, Gateway HPA `2..5`, private metrics, external DB/Redis/RabbitMQ).
- Existing k3d lab scripts (`deploy/kubernetes/{lab.ps1,deploy.ps1,monitoring.ps1,telemetry.ps1,scale.ps1,db-audit.ps1,render.py,validate.py}`) remain fully preserved.

## 6. Azure DEV Compatibility & Rollback

- Azure DEV (`deploy/azure/`, `azure-dev` GitHub Environment, Key Vault secret sync, Caddy HTTPS) is **untouched** and never triggered by feature branches.
- Rollback on Azure VM continues to use `deploy/azure/rollback.sh` with pinned `sha-<12>` GHCR tags.
- Observability containers are **not** deployed to Azure VM automatically to preserve the 16 GiB RAM budget of `vm-homecare-dev`.

## 7. Remaining AI Agent Integration Requirements (`homecare-ai-agent`, Read-Only)

1. Expose Prometheus metrics (`/metrics`) and configure `OTEL_EXPORTER_OTLP_ENDPOINT=http://alloy:4317` with W3C `traceparent` propagation in `homecare-ai-agent` FastAPI + Worker when tracing across Gateway → AI Agent is desired.
2. Publish a `sha-<12>` image tag on `main` (already implemented in `publish-image.yml`) and pass `E2E_AI_IMAGE=ghcr.io/tanh1603/homecare-ai-agent:sha-<12>` when running `homecare-api/e2e/scripts/e2e.ps1 start -Profile full`.
