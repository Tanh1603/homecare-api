# Performance & Reliability Results Ledger

> **Policy:** Only measured, reproducible results are recorded here. No benchmark numbers are fabricated.

## Automated Offline Verification

| Check | Command | Status | Evidence |
| --- | --- | --- | --- |
| k6 open-model scenario guard (`scenarios.mjs`) | `node docs/QA/performance/test.mjs` | `PASS` | Enforces loopback-only URLs, `phase:measure` tagging, warmup separation, flat `breakpoint` plateaus, and `spike` VU pre-allocation |
| k6 summary aggregator (`summarize.py`) | `python3 -m unittest discover -s docs/QA/performance -p 'test_*.py' -v` | `PASS` | 3/3 unit tests passed (legacy fallback, `{phase:measure}` preference, `dropped_iterations`) |
| Platform & Compose config validation | `uv run --with pyyaml python3 deploy/observability/validate_observability.py` | `PASS` | Validated observability YAMLs, 9 Grafana dashboards, Kustomize overlays, Alloy healthcheck, and Compose memory/GC headroom |
| `dev.sh` regression suite | `python3 tests/test_dev_sh.py` | `PASS` | Verified `compose-logs`, `compose-status`, `compose-stop`, `full`, and custom `--env-file` |
| Gateway resilience & bulkhead suite | `./gradlew :services:gateway-service:test --no-daemon` | `PASS` | Verified CircuitBreaker open/half-open/close lifecycle and 40 concurrent calls without `BulkheadFullException` |

## Live Benchmark Matrix (Docker Compose — Open-Model Arrival-Rate Suite)

- **Environment:** Linux VM (4 vCPU, 15 GiB RAM), Docker Compose single-replica stack (`compose.infra.yml` + `compose.observability.yml` + `compose.app.yml`), `HOMECARE_CACHE_CATEGORIES=true`, `GATEWAY_SPRING_PROFILES=resilience`, `OTEL_ENABLED=true`, G1GC (`-XX:+UseG1GC -XX:MaxGCPauseMillis=100`), container memory `768M` (business services) / `640M` (gateway) / `512M` (discovery).
- **Methodology:** Open-model arrival-rate (`constant-arrival-rate` / `ramping-arrival-rate`, no `sleep(1)`), 15s `warmup` (`5 req/s`, excluded from thresholds/metrics via `{phase:measure}`).

### Open-Model k6 Scenario Measurements (`{phase:measure}`)

| Scenario | Target Rate / Pattern | Measured Reqs | P50 / P95 / P99 (ms) | Max (ms) | Error Rate | Dropped Iters | Status |
| --- | --- | ---: | --- | ---: | ---: | ---: | --- |
| `smoke` | `2 req/s` × `10s` (`/service-categories`) | 21 | `9.62 / 15.80 / 147.23` | 180.09 | `0.00%` | 0 | `PASS` |
| `baseline` | `10 req/s` × `1m` (`/service-categories`, cached) | 600 | `12.06 / 41.08 / 151.44` | 657.43 | `0.00%` | 0 | `PASS` |
| `catalog` | `20 req/s` × `1m` (`/service-categories`, cached) | 1,200 | `9.81 / 34.96 / 135.23` | 484.85 | `0.00%` | 0 | `PASS` |
| `search` | `15 req/s` × `1m` (`/services?keyword=Daikin`) | 900 | `26.78 / 48.30 / 103.34` | 246.45 | `0.00%` | 0 | `PASS` |
| `mixed` | `25 req/s` × `2m` (3 catalog routes) | 3,001 | `15.54 / 46.67 / 111.47` | 476.35 | `0.00%` | 0 | `PASS` |
| `spike` | `5 → 80 req/s` in `5s`, hold `15s` (`preAllocatedVUs: 80`) | 1,837 | `7.03 / 77.21 / 226.01` | 328.10 | `0.00%` | 0 | `PASS` |
| `breakpoint` | Step-up `10 → 20 → 30 → 40 → 50 → 60 → 80 → 100 req/s` (`5s` ramp + `25s` hold/tier, mixed) | 11,475 | `13.87 / 72.09 / 254.63` | 760.42 | `0.00%` | 0 | `PASS` (Max Sustainable RPS `>= 100 req/s`) |

### Isolated Mixed Read/Write (`mixed_rw` 80% Read / 15% `POST /bookings` / 5% `POST /orders` — 3-Run Median)

- **Environment:** Isolated `HOMECARE_ENV=test` (`homecare-test-shared`, gateway `:18081`, local JWKS `e2e-jwks-test:18091`, 7 dedicated `*_test` DBs, `redis-test` DB `/1`, `rabbitmq-test` vhost `test`, `FCM_CREDENTIALS_JSON=""`, `VNPAY_REFUND_ENABLED=false`, `COMMERCE_COD_ENABLED=true`, `HOMECARE_QUOTA_ENABLED=false`, Hikari `POOL_MAX=10`, G1GC, full `bench.py reset` between runs).
- **Workload:** `10 req/s` × `30s` measure (`10s` warmup excluded via `{phase:measure}`), 12 synthetic customers + addresses, 18 products (`100,000` stock/product), conflict-free booking slots across 54 materialized shift windows.

| Run | Measured Reqs | Read / Bookings / Orders | P50 / P95 / P99 (ms) | Infra Err / Biz Reject / 429 | Dropped | Data Integrity |
| --- | ---: | --- | --- | --- | ---: | --- |
| `run-1` (cold JIT) | 301 | `241 / 45 / 15` | `122.02 / 2190.23 / 3691.12` | `0.00% / 0.00% / 0.00%` | 0 | `PASS` |
| `run-2` | 301 | `241 / 45 / 15` | `26.00 / 649.37 / 1262.10` | `0.00% / 0.00% / 0.00%` | 0 | `PASS` |
| `run-3` | 301 | `241 / 45 / 15` | `26.95 / 430.93 / 863.69` | `0.00% / 0.00% / 0.00%` | 0 | `PASS` |
| **Median (3 runs)** | **301** | **`241 / 45 / 15`** | **`26.95 / 649.37 / 1262.10`** | **`0.00% / 0.00% / 0.00%`** | **0** | **`PASS` (45 bookings, 15 COD orders, 0 violations)** |

### Experiment Matrix Status (A–G)

| Experiment | Target | Status | P50 / P95 / P99 | Error Rate | Notes |
| --- | --- | --- | --- | --- | --- |
| **A — Compose Baseline (`cache=false`)** | `127.0.0.1:8080` | `NOT_RUN` | — | — | Run `baseline` with `HOMECARE_CACHE_CATEGORIES=false` to capture uncached delta against B |
| **B — Compose + Redis Cache + G1GC** | `127.0.0.1:8080` | `PASS` | `9.81 / 34.96 / 135.23 ms` (`catalog` @ 20 req/s) | `0.00%` | Redis key `hc:local:categories:v1:initial` verified (`homecare_category_cache_total` hit/miss); `breakpoint` sustained `>= 100 req/s` with `0` dropped iterations |
| **C — DB Query Plan Compare** | `k3d-homecare` | `NOT_RUN` | — | — | Run `.\deploy\kubernetes\db-audit.ps1 -CompareBookingPlan` |
| **D — Compose + Resilience & Quota** | `127.0.0.1:8080` | `PASS` | `46–93 ms` recovery probes | `0.00%` (post-recovery) | Verified CircuitBreaker `CLOSED → OPEN` (on `provider-service` pause) → fast-fail `503` → `CLOSED` after 30s; verified `RateLimitFilter` `HTTP 429` + `Retry-After: 1` (`129×200`, `6×429` on 135-req burst) |
| **E — k3d Single Replica** | `127.0.0.1:18080` | `NOT_RUN` | — | — | Requires active `k3d-homecare` cluster |
| **F — k3d Fixed Replicas** | `127.0.0.1:18080` | `NOT_RUN` | — | — | Requires active `k3d-homecare` cluster |
| **G — k3d Gateway HPA & Recovery** | `127.0.0.1:18080` | `NOT_RUN` | — | — | Run `.\deploy\kubernetes\scale.ps1 -Service gateway -Action recovery` |
