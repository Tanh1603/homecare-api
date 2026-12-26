# Performance & Reliability Results Ledger

> **Policy:** Only measured, reproducible results are recorded here. No benchmark numbers are fabricated.

## Automated Offline Verification

| Check | Command | Status | Evidence |
| --- | --- | --- | --- |
| k6 open-model scenario guard (`scenarios.mjs`) | `node docs/QA/performance/test.mjs` | `PASS` | Enforces loopback-only URLs, `phase:measure` tagging, warmup separation, flat `breakpoint` plateaus, and `spike` VU pre-allocation |
| k6 summary & lifecycle regression suite (`test_bench.py`, `test_summary.py`) | `python3 -m unittest discover -s docs/QA/performance -p 'test_*.py' -v` | `PASS` | 28/28 unit tests passed (25 `bench.py` regression tests covering P0/P1 guards, capacity planning, K8s `envFrom`/Secret fail-closed preflight, pre-reset identity gate, breakpoint classification, aborted reports + 3 `summarize.py` tests) |
| Platform & Compose config validation | `/usr/bin/python3 deploy/observability/validate_observability.py` | `PASS` | Validated observability YAMLs, 9 Grafana dashboards, Kustomize overlays, Alloy healthcheck, and Compose memory/GC headroom |
| `dev.sh` regression suite | `python3 tests/test_dev_sh.py` | `PASS` | Verified `compose-logs`, `compose-status`, `compose-stop`, `full`, and custom `--env-file` |
| Gateway resilience & bulkhead suite | `./gradlew :services:gateway-service:test --no-daemon` | `PASS` | Verified CircuitBreaker open/half-open/close lifecycle and 40 concurrent calls without `BulkheadFullException` |

## Live Benchmark Matrix (Docker Compose — Open-Model Arrival-Rate Suite)

- **Environment:** Linux VM (4 vCPU, 15.64 GiB RAM), Docker Compose single-replica stack (`compose.infra.yml` + `compose.observability.yml` + `compose.app.yml`), `HOMECARE_CACHE_CATEGORIES=true`, `GATEWAY_SPRING_PROFILES=resilience`, `OTEL_ENABLED=true`, G1GC (`-XX:+UseG1GC -XX:MaxGCPauseMillis=100`), container memory `768M` (business services) / `640M` (gateway) / `512M` (discovery).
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

### Isolated Mixed Read/Write (`mixed_rw` — Capacity-Verified Runs)

- **Environment:** Isolated `HOMECARE_ENV=test` (`homecare-test-shared`, gateway `:18081`, local JWKS `e2e-jwks-test:18091`, 7 dedicated `*_test` DBs, `redis-test` DB `/1`, `rabbitmq-test` vhost `test`, `FCM_CREDENTIALS_JSON=""`, `VNPAY_REFUND_ENABLED=false`, `COMMERCE_COD_ENABLED=true`, `HOMECARE_QUOTA_ENABLED=false`, Hikari `POOL_MAX=10`, G1GC, container limits `768M`/`640M`/`512M`, pinned `grafana/k6:2.4.0`, machine `4 vCPU / 15.64 GiB RAM`).
- **Dataset & Verified Capacity (`datasetFingerprint: 8f85ba1b697c19e4`):** `12` synthetic customers, `3` providers, `1` AC service offering, `18` products (`100,000` stock/product), `6` categories, **`13` eligible active technicians** (`AC_CLEANING_MAINTENANCE`), **`572` usable measure booking windows**, **`130` usable warmup booking windows** (verified directly from `provider_test.schedule_windows`, safety margin `1.25×`).
- **Methodology Note:** Eliminating the `0.33%` (`1/45`) `409 NO_AVAILABLE_TECHNICIAN` rejection observed in earlier single-technician runs (`b06579b`) is a **benchmark fixture-capacity correction** (provisioning 13 eligible technicians via standard domain APIs without weakening booking availability validation or locking), not an application code change.

#### Experiment A — `mixed_rw` Baseline (`10 RPS × 30s`, `10s` Read+Write Warmup, 3 Independent Runs)

| Run | Exit | Status | Reset | Integrity (`expected == persisted`) | Reqs | Achieved RPS | Read / Booking / Order | P50 / P95 / P99 (ms) | Infra Err / Biz Reject / Exhausted | SLO (`P95<1s`, `err<1%`) | Dropped |
| --- | ---: | --- | :---: | --- | ---: | ---: | --- | --- | --- | :---: | ---: |
| `run-1` | 0 | `PASSED` | `PASS` | `PASS` (`45/45` bookings, `15/15` orders) | 301 | `7.52` | `241 / 45 / 15` | `24.51 / 192.57 / 425.41` | `0.00% / 0.00% / 0` | `PASS` | 0 |
| `run-2` | 0 | `PASSED` | `PASS` | `PASS` (`45/45` bookings, `15/15` orders) | 301 | `7.51` | `241 / 45 / 15` | `25.75 / 225.28 / 775.67` | `0.00% / 0.00% / 0` | `PASS` | 0 |
| `run-3` | 99 | `THRESHOLD_FAILED` | `PASS` | `PASS` (`45/45` bookings, `15/15` orders) | 300 | `7.50` | `240 / 45 / 15` | `21.92 / 1142.13 / 1606.24` | `0.00% / 0.00% / 0` | `FAIL` | 0 |
| **Median (3 runs)** | — | **`FAIL` (2/3 SLO)** | **`PASS`** | **`PASS` (`135/135` bookings, `45/45` orders, `0` violations)** | **301** | **`7.51`** | **`241 / 45 / 15`** | **`24.51 / 225.28 / 775.67`** | **`0.00% / 0.00% / 0`** | **`2/3` runs (Median `PASS`)** | **0** |

> Note: k6 reports `http_reqs{phase:measure}` rate over total test wall-clock (`warmup + measure = 40s`), so `301 / 40s = 7.52 req/s` corresponds to `10.03 req/s` during the `30s` measurement window. Run 3 experienced a transient `P95 = 1142.13 ms` latency spike; `bench.py` correctly propagated exit code `99` and marked `overallPassed=False` while keeping `allHttpSuccess=True` and `allIntegrityPassed=True`.

#### Experiment B — `mixed_rw` Default Load (`25 RPS × 120s`, `15s` Read+Write Warmup, 3 Independent Runs)

| Run | Exit | Status | Reset | Integrity (`expected == persisted`) | Reqs | Achieved RPS | Read / Booking / Order | P50 / P95 / P99 (ms) | Infra Err / Biz Reject / Exhausted | SLO (`P95<1s`, `err<1%`) | Dropped |
| --- | ---: | --- | :---: | --- | ---: | ---: | --- | --- | --- | :---: | ---: |
| `run-1` | 0 | `PASSED` | `PASS` | `PASS` (`450/450` bookings, `150/150` orders) | 3,000 | `22.20` | `2,400 / 450 / 150` | `21.10 / 407.76 / 1068.40` | `0.00% / 0.00% / 0` | `PASS` | 0 |
| `run-2` | 0 | `PASSED` | `PASS` | `PASS` (`450/450` bookings, `150/150` orders) | 3,001 | `22.14` | `2,401 / 450 / 150` | `18.69 / 280.90 / 593.36` | `0.00% / 0.00% / 0` | `PASS` | 0 |
| `run-3` | 0 | `PASSED` | `PASS` | `PASS` (`450/450` bookings, `150/150` orders) | 3,001 | `22.23` | `2,401 / 450 / 150` | `20.11 / 321.94 / 934.23` | `0.00% / 0.00% / 0` | `PASS` | 0 |
| **Median (3 runs)** | **0** | **`PASSED`** | **`PASS`** | **`PASS` (`1,350/1,350` bookings, `450/450` orders, `0` violations)** | **3,001** | **`22.20`** | **`2,401 / 450 / 150`** | **`20.11 / 321.94 / 934.23`** | **`0.00% / 0.00% / 0`** | **`PASS` (3/3)** | **0** |

> Note: Over the `120s` measurement window, `3,001 reqs / 120s = 25.01 req/s` achieved (k6 reports `22.20 req/s` divided across total `135s` warmup+measure wall-clock). Across 3 runs: **9,002 total HTTP requests**, **7,202 reads (80.00%)**, **1,350 / 1,350 bookings (15.00%, 100% success)**, **450 / 450 COD orders (5.00%, 100% success)**, **0% HTTP/infra errors**, **0% business rejections**, **0 fixture exhaustion**, **0 dropped iterations**, and **0 PostgreSQL integrity violations**.

#### Historical Reference — Earlier Single-Technician `mixed_rw` Runs (Preserved, Not Overwritten)

- **Commit `b06579b` (`10 RPS × 30s`, 1 eligible technician / 44 measure slots):** 3/3 SLO `PASS`, median `P50=28.55 ms / P95=336.23 ms / P99=1373.68 ms`, `44/44` bookings + `15/15` orders reconciled per run, `0.33%` (`1/301`) `409 NO_AVAILABLE_TECHNICIAN` on booking #45 due to 44-slot single-technician wrap.
- **Commit `350139c` (`10 RPS × 30s`, category-only warmup):** `run-1` cold-start `P95=2190.23 ms` (`SLO FAIL`, `exit_code=99`), `run-2` `P95=649.37 ms` (`PASS`), `run-3` `P95=430.93 ms` (`PASS`).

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
