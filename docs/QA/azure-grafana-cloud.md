# HomeCare Azure — Grafana Cloud Integration & Operations Runbook

> **Architecture:** One lightweight `grafana/alloy:v1.10.2` container (`<= 256 MiB` RAM, `<= 0.35 vCPU`, zero public ports) on the existing Azure VM (`vm-homecare-dev`) forwards private Spring Boot metrics, genuine VM host metrics, and opt-in OTLP traces/logs to **Grafana Cloud**. Self-hosted local observability (`compose.observability.yml`) remains unchanged for local development.

---

## 1. Create / Select Grafana Cloud Stack & Gather Endpoints

1. Sign in to [Grafana Cloud](https://grafana.com/) and open your stack's **Cloud Portal → Details**.
2. **Prometheus `remote_write` endpoint & instance ID:**
   - Open **Prometheus → Details** in the Cloud Portal.
   - Copy **Remote Write Endpoint** → `GRAFANA_CLOUD_PROMETHEUS_URL` (must start with `https://`, e.g. `https://prometheus-prod-XX-<region>.grafana.net/api/prom/push`).
   - Copy **Username / Instance ID** (numeric) → `GRAFANA_CLOUD_PROMETHEUS_USERNAME`.
3. **OTLP Gateway endpoint & instance ID:**
   - Open **OpenTelemetry → Configure** in the Cloud Portal.
   - Copy **OTLP Endpoint** → `GRAFANA_CLOUD_OTLP_ENDPOINT` (e.g. `https://otlp-gateway-prod-<region>.grafana.net/otlp`).
   - Copy **Instance ID** → `GRAFANA_CLOUD_OTLP_USERNAME` *(note: may differ from Prometheus Instance ID — do not assume they are identical)*.
4. **Create a scoped ingestion Access Policy Token:**
   - Open **Access Policies → Create access policy**, scoped to your single stack only.
   - Grant minimum write-only ingestion scopes: `metrics:write`, `traces:write`, `logs:write` (do **not** grant admin or dashboard write scopes to the ingestion token).
   - Create a token → `GRAFANA_CLOUD_ACCESS_POLICY_TOKEN` (never commit to Git or paste into logs).

---

## 2. Configure Azure `.env` & Sync to GitHub / Azure Key Vault

Edit your local gitignored `deploy/azure/.env` (never committed):

### Stage A — Enable Metrics Only (Recommended First Step)
```dotenv
HOMECARE_OBSERVABILITY_ENV=azure-dev
GRAFANA_CLOUD_ENABLED=true
GRAFANA_CLOUD_PROMETHEUS_URL=https://prometheus-prod-XX-<region>.grafana.net/api/prom/push
GRAFANA_CLOUD_PROMETHEUS_USERNAME=<prometheus-instance-id>
GRAFANA_CLOUD_OTLP_ENDPOINT=https://otlp-gateway-prod-<region>.grafana.net/otlp
GRAFANA_CLOUD_OTLP_USERNAME=<otlp-instance-id>
GRAFANA_CLOUD_ACCESS_POLICY_TOKEN=<scoped-ingestion-token>
GRAFANA_CLOUD_METRICS_ENABLED=true
GRAFANA_CLOUD_LOGS_ENABLED=false
GRAFANA_CLOUD_TRACES_ENABLED=false
GRAFANA_CLOUD_SCRAPE_INTERVAL=60s
OTEL_ENABLED=false
```

### Stage B — Enable Sampled Distributed Tracing (10% Default)
```dotenv
GRAFANA_CLOUD_TRACES_ENABLED=true
OTEL_ENABLED=true
OTEL_EXPORTER_OTLP_ENDPOINT=http://alloy:4318
OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
OTEL_METRICS_EXPORTER=none
OTEL_TRACES_EXPORTER=otlp
OTEL_LOGS_EXPORTER=none
OTEL_TRACES_SAMPLER=parentbased_traceidratio
OTEL_TRACES_SAMPLER_ARG=0.1
```
*(For short authorized thesis demos, you may temporarily raise `OTEL_TRACES_SAMPLER_ARG=0.5` and revert to `0.1` afterward.)*

### Stage C — Enable Logs Only After Sanitization Verification
Keep `GRAFANA_CLOUD_LOGS_ENABLED=false` and `OTEL_LOGS_EXPORTER=none` until you verify in local tests that `deploy/azure/alloy/config.alloy`'s `otelcol.processor.filter.drop_sensitive_logs` and `otelcol.processor.transform.redact` strip all JWTs, cookies, passwords, payment hashes, and customer PII. Then set `GRAFANA_CLOUD_LOGS_ENABLED=true` and `OTEL_LOGS_EXPORTER=otlp`.

### Upload `.env` to GitHub Environment Secret (which `deploy-azure.yml` syncs to Azure Key Vault)
```powershell
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1 -WhatIf
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1
```
During deployment, `deploy.sh` writes `GRAFANA_CLOUD_ACCESS_POLICY_TOKEN` atomically to `/opt/homecare/api/.secrets/grafana_cloud_token` (`chmod 600`) and mounts it read-only into `alloy` at `/run/secrets/grafana_cloud_token`. **Java backend containers never receive the Grafana Cloud token.**

---

## 3. Deploy & Verify on Azure VM

Run `Deploy API to Azure DEV` (`.github/workflows/deploy-azure.yml`) with a pinned `sha-*` tag. On the VM (via SSH or `az vm run-command invoke`), verify:

```bash
# 1. VM resource audit (S09)
bash /opt/homecare/api/vm-audit.sh

# 2. Container status (10 API + 1 Alloy)
docker ps --format 'table {{.Names}}\t{{.Status}}'

# 3. Local Alloy readiness (never exposed publicly)
docker exec alloy bash -c "exec 3<>/dev/tcp/127.0.0.1/12345 && printf 'GET /-/ready HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n' >&3 && grep -q '200 OK' <&3"

# 4. Private scrape target check (internal port 9091)
docker exec alloy bash -c "exec 3<>/dev/tcp/gateway/9091 && printf 'GET /actuator/prometheus HTTP/1.1\r\nHost: gateway\r\nConnection: close\r\n\r\n' >&3 && head -n 5 <&3"

# 5. Application healthcheck & public HTTPS smoke
bash /opt/homecare/api/healthcheck.sh
curl -fsS https://<HOMECARE_DOMAIN>/healthz
curl -s -o /dev/null -w '%{http_code}\n' https://<HOMECARE_DOMAIN>/actuator/health   # expect 403
```

---

## 4. Dashboards & Grafana Explore Queries

Reuse the existing 9 dashboard JSON files in [deploy/observability/grafana/dashboards/](../../deploy/observability/grafana/dashboards/) — import them via **Grafana Cloud → Dashboards → New → Import** and select your Grafana Cloud Prometheus datasource:

| Existing Dashboard | Works on Azure Alloy Out-of-Box? | Dependency Notes |
|---|---|---|
| `01-system-overview.json` | ✅ Yes | Uses `http_server_requests_seconds_*` + `up` |
| `02-api-gateway.json` | ✅ Yes | Gateway routes, rate limit (`homecare_quota_*`), Resilience4j circuit breakers |
| `03-microservices.json` | ✅ Yes | Spring Boot Actuator `:9091` across all 9 Java services |
| `04-jvm-and-pools.json` | ✅ Yes | `jvm_memory_used_bytes`, `jvm_gc_*`, `hikaricp_connections_*` |
| `05-postgresql.json` | ⚠️ Partial | App HikariCP pools work; `pg_stat_*` panels require external `postgres_exporter` (not connected to Neon admin) |
| `06-redis.json` | ⚠️ Partial | App `homecare_category_cache_*` & Lettuce metrics work; `redis_*` panels require `redis_exporter` |
| `07-rabbitmq.json` | ⚠️ Partial | Spring AMQP client metrics work; broker queue panels require CloudAMQP exporter |
| `08-business-operations.json` | ✅ Yes | Custom HomeCare domain Micrometer counters |
| `09-kubernetes-workloads.json` | ℹ️ K8s Only | Use on local `k3d-homecare` / K8s environments |

For **Azure VM Resources**, import Grafana's standard Node Exporter dashboard (e.g. ID `1860`) filtered by `job="azure-vm-host", environment="azure-dev"` (fed by Alloy's built-in `prometheus.exporter.unix`).

### Example PromQL & Explore Queries
- **Throughput (RPS):** `sum(rate(http_server_requests_seconds_count{environment="azure-dev",service="gateway-service"}[5m]))`
- **P95 / P99 Latency:** `histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{environment="azure-dev",service="gateway-service"}[5m])))`
- **HTTP 5xx Rate (%):** `100 * sum(rate(http_server_requests_seconds_count{environment="azure-dev",status=~"5.."}[5m])) / sum(rate(http_server_requests_seconds_count{environment="azure-dev"}[5m]))`
- **Gateway Rate Limit Rejections:** `sum(rate(http_server_requests_seconds_count{environment="azure-dev",service="gateway-service",status="429"}[5m]))`
- **Category Cache Hit Ratio:** `sum(rate(cache_gets_total{environment="azure-dev",result="hit"}[5m])) / sum(rate(cache_gets_total{environment="azure-dev"}[5m]))`
- **JVM Heap Usage (%):** `100 * sum by (service) (jvm_memory_used_bytes{environment="azure-dev",area="heap"}) / sum by (service) (jvm_memory_max_bytes{environment="azure-dev",area="heap"})`
- **HikariCP Pool Saturation (%):** `100 * hikaricp_connections_active{environment="azure-dev"} / hikaricp_connections_max{environment="azure-dev"}`
- **Explore Logs / Traces:** Filter by `service.name` + `deployment.environment.name="azure-dev"`; click `trace_id` to jump directly between Tempo traces and Loki logs.

---

## 5. Alerting & Free-Tier Cost Control

Create alert rules in **Grafana Cloud → Alerting → Alert rules** (reusing thresholds from [deploy/observability/prometheus/alerts.yml](../../deploy/observability/prometheus/alerts.yml)):
- **API Gateway Down:** `up{service="gateway-service",environment="azure-dev"} == 0` for `1m`
- **Scrape Target Down:** `up{environment="azure-dev"} == 0` for `2m`
- **Elevated HTTP 5xx:** 5xx ratio `> 2%` for `5m`
- **Sustained High P95:** Gateway P95 `> 1.0s` for `5m`
- **HikariCP Saturation:** `hikaricp_connections_active / hikaricp_connections_max > 0.85` for `3m`
- **VM Memory Pressure:** `(1 - node_memory_MemAvailable_bytes / node_memory_MemTotal_bytes) > 0.85` for `5m`
- **VM Disk Pressure:** `(1 - node_filesystem_avail_bytes{mountpoint="/"} / node_filesystem_size_bytes{mountpoint="/"}) > 0.85` for `5m`
- **Circuit Breaker Open:** `resilience4j_circuitbreaker_state{state="open"} == 1` for `1m`
- **Missing Telemetry / Alloy Export Failures:** `absent(up{environment="azure-dev"})` for `5m` or `rate(prometheus_remote_storage_samples_failed_total[5m]) > 0`

**Cost Control (Azure Students / Grafana Free Tier):**
- Check **Grafana Cloud → Billing / Usage** weekly (Free tier: 10k active series, 50 GB logs, 50 GB traces).
- Keep `GRAFANA_CLOUD_SCRAPE_INTERVAL=60s`, `OTEL_TRACES_SAMPLER_ARG=0.1`, `OTEL_METRICS_EXPORTER=none`, and `OTEL_LOGS_EXPORTER=none` by default.

---

## 6. Disable, Rotate Credentials, Rollback & Troubleshooting

- **Disable Grafana Cloud:** Set `GRAFANA_CLOUD_ENABLED=false` and `OTEL_ENABLED=false` in `.env`, re-run `sync-env.ps1`, and deploy (optionally set `GRAFANA_CLOUD_STOP_ON_DISABLE=true` to stop `alloy` while preserving WAL volume).
- **Rotate Token:** Create a new scoped token in Grafana Cloud, update `GRAFANA_CLOUD_ACCESS_POLICY_TOKEN` in `.env`, run `sync-env.ps1`, redeploy (`deploy.sh` atomically replaces `.secrets/grafana_cloud_token`), verify ingestion, then revoke the old token.
- **Rollback:** Trigger `Deploy API to Azure DEV` with `action=rollback` and `confirm_schema_compat=true`.
- **Troubleshooting Missing Telemetry:**
  1. `docker logs --tail 100 alloy` — check for `401 Unauthorized` (wrong token/instance ID) or DNS/TLS errors.
  2. Verify `/opt/homecare/api/.secrets/grafana_cloud_token` exists and is non-empty (`chmod 600`).
  3. Confirm core API traffic stays healthy (`healthcheck.sh`) even when Grafana Cloud is unreachable.
