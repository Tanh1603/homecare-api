# Phase 1 — Kubernetes Runtime Scaling & Resilience Report (S03–S07, S21)

- **Date (UTC):** 2026-12-26
- **Branch:** `feat/kubernetes-runtime-scaling` (based on `develop` @ `3e2fcc1`)
- **Runner:** Pinned `grafana/k6:2.4.0` via Docker (`--network=host`), reusing [run.js](./run.js) and [scenarios.mjs](./scenarios.mjs)
- **Orchestrator:** [k8s_scaling.py](./k8s_scaling.py) (reusing `bench.py` `build_k6_command` / `classify_k6_run` and `summarize.py` `extract_run`)
- **Cluster Runtime:** `k3d v5.9.0` / `k3s v1.35.5-k3s1` (`k3d-homecare`, 1 server node, Traefik Ingress on `127.0.0.1:18080`)
- **Host / VM Environment:** Windows Docker Desktop Linux VM (`9.62 GiB` memory limit)
- **Workload Scope:** Public **read-only** `mixed` catalog workload (`/service-categories`, `/services`, `/products`), `HOMECARE_QUOTA_ENABLED=false` (rate limiting disabled), `HOMECARE_CACHE_CATEGORIES=false` (default baseline), downstream services fixed at **1 replica** each, HPA disabled during fixed-replica comparisons.
- **Important Isolation Note:** These results measure **read-only** Gateway scaling and **must not** be compared directly against previous S02 `mixed_rw` (80/15/5 read/write) benchmarks.

---

## 1. Environment & Fairness Controls

| Control | Docker Compose (`homecare-backend-dev`) | Kubernetes (`k3d-homecare`) |
|---|---|---|
| Entrypoint | `127.0.0.1:8080` (direct container port) | `127.0.0.1:18080` (k3d LB → Traefik → `gateway-service:8080`) |
| Service Discovery | Eureka (`discovery-service`) | Kubernetes DNS (`EUREKA_ENABLED=false`) |
| JVM Options | `-XX:+UseG1GC -XX:MaxGCPauseMillis=100 -Xms256m -Xmx384m -XX:MaxMetaspaceSize=256m` | `-XX:+UseSerialGC -Xms128m -Xmx384m` |
| Gateway Resource Config | Limit: `0.50 CPU / 640Mi`, Reservation: `0.10 CPU / 200Mi` | Request: `200m CPU / 384Mi`, Limit: `1Gi` RAM (no CPU limit) |
| Rate Limiting & Cache | Disabled (`HOMECARE_QUOTA_ENABLED=false`, cache off) | Disabled (`HOMECARE_QUOTA_ENABLED=false`, cache off) |
| Downstream Replicas | 1 replica per service (7 services) | 1 replica per service (7 services) |
| Catalog Dataset | `/service-categories: 6`, `/services: 6`, `/products: 13` | `/service-categories: 6`, `/services: 7`, `/products: 17` |
| Warm-up & Measurement | 15s warm-up (5 RPS) excluded from Achieved RPS & CPU/RAM averages | 15s warm-up (5 RPS) excluded from Achieved RPS & CPU/RAM averages |
| Stack Isolation | `k3d-homecare` stopped during Compose runs | Compose stack stopped during K8s runs |

> **Metric note on Achieved RPS:** k6 2.4.0's `http_reqs{phase:measure}.rate` divides measured requests by total test duration including the 15s warm-up (e.g., `3000 / 135s = 22.22 RPS`). Tables below report **effective measurement-phase RPS** (`measured_requests / effective_measure_sec`) alongside k6's raw reported rate for full transparency. All fixed-replica rows are **3-run medians** (never pooled percentiles).

---

## 2. Task Completion Matrix

| Task | Scope | Status | Evidence |
|---|---|---|---|
| S03 | Bootstrap Kubernetes (`k3d-homecare`) from empty cluster | ✅ Done | k3s v1.35.5-k3s1, 7 Postgres DBs, Redis, RabbitMQ, local JWKS, 8 microservices rolled out |
| S04 | Benchmark K8s Gateway × 1 (25 RPS × 120s × 3 + 140 RPS × 60s × 3) | ✅ Done | 6/6 valid runs passed, `0.0%` error |
| S05 | Benchmark K8s Gateway × 2 and × 3 (25 RPS & 140 RPS × 3 each) | ✅ Done | 12/12 valid runs passed, `0.0%` error |
| S06 | Test HPA automatic scale-up (`1→2→3`) and scale-down (`3→1`) | ✅ Done | `AUTOSCALING_VERIFIED` at 140 RPS × 3m + 180s cooldown |
| S07 | Test Gateway Pod failure and recovery (2 replicas & 1 replica) | ✅ Done | 2 replicas: `99.9445%` avail (`10.67s` deploy recovery); 1 replica: `91.2121%` avail (`10.52s` self-heal) |
| S21 | Verify actual load balancing across Gateway Pods (integrated in S05–S07) | ✅ Done | Per-pod `/actuator/prometheus` `spring_cloud_gateway_requests_seconds_count`: exact `50/50%` (×2) and `33.3/33.3/33.3%` (×3) |

---

## 3. Initial Comparison — 25 RPS × 120s (3-Run Medians, Read-Only `mixed`)

| Deployment | Valid Runs | Target RPS | Achieved RPS (k6 raw) | P50 (ms) | P95 (ms) | P99 (ms) | Error Rate | Dropped Iter | GW CPU / Pod (m) | GW RAM / Pod (Mi) | Total GW CPU / RAM | Total Stack CPU / RAM | S21 Pod Share (Ratio) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| **Docker Compose** (1 GW) | 3/3 | 25 | 25.008 (22.228) | 6.91 | 10.75 | 42.77 | 0.0% | 0 | 71.3 | 441.2 | 71.3m / 441.2Mi | 336.2m / 4904.4Mi | N/A (single container) |
| **K8s × 1** (S04) | 3/3 | 25 | 25.008 (22.228) | 6.85 | 9.46 | 11.25 | 0.0% | 0 | 61.6 | 359.1 | 61.6m / 359.1Mi | 227.0m / 4061.7Mi | `100.0%` (1.00) |
| **K8s × 2** (S05+S21) | 3/3 | 25 | 25.008 (22.229) | 5.94 | 8.79 | 10.62 | 0.0% | 0 | 39.2 | 358.4 | 78.4m / 716.8Mi | 180.3m / 4475.1Mi | `50.0% / 50.0%` (1.00) |
| **K8s × 3** (S05+S21) | 3/3 | 25 | 25.000 (22.222) | 5.66 | 8.57 | 10.62 | 0.0% | 0 | 26.4 | 355.1 | 79.1m / 1065.2Mi | 167.4m / 4839.6Mi | `33.33% / 33.33% / 33.33%` (1.00) |

**Findings at 25 RPS:**
- **Not CPU-saturated:** 1 K8s Gateway pod uses only `61.6m` CPU (`~30.8%` of its `200m` request; steady Run 3: `55.1m`).
- **Linear per-pod CPU reduction:** Scaling `1 → 2 → 3` reduces per-pod Gateway CPU by `-36.4%` (`39.2m`) and `-57.1%` (`26.4m`) while total Gateway CPU stays nearly flat (`61.6m → 78.4m → 79.1m`) and Gateway RAM scales linearly (`359Mi → 717Mi → 1065Mi`).
- **Latency:** P95 improves only slightly (`9.46ms → 8.79ms → 8.57ms`) because 1 pod already has ample headroom at 25 RPS.
- **S21 Load Balancing:** Exact uniform distribution (`50.0/50.0%` and `33.33/33.33/33.33%`, max/min ratio `1.00`).

---

## 4. Higher-Load Comparison — 140 RPS × 60s (3-Run Medians, Read-Only `mixed`)

Because 25 RPS did not saturate a single Gateway pod (and would not cross the 70% HPA threshold of `140m`), a higher-load comparison was executed at **140 RPS** (which pushes 1 Gateway pod above `140m` / 70% of `200m` request):

| Deployment | Valid Runs | Target RPS | Achieved RPS (k6 raw) | P50 (ms) | P95 (ms) | P99 (ms) | Error Rate | Dropped Iter | GW CPU / Pod (m) | GW RAM / Pod (Mi) | Total GW CPU / RAM | Total Stack CPU / RAM | S21 Pod Share (Ratio) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| **Docker Compose** (1 GW) | 3/3 | 140 | 140.000 (111.997) | 4.35 | 27.07 | 73.13 | 0.0% | 0 | 207.7 | 449.4 | 207.7m / 449.4Mi | 610.1m / 4888.9Mi | N/A (single container) |
| **K8s × 1** | 3/3 | 140 | 140.000 (111.998) | 4.51 | 7.42 | 9.21 | 0.0% | 0 | 148.0 | 374.9 | 148.0m / 374.9Mi | 409.0m / 4211.1Mi | `100.0%` (1.00) |
| **K8s × 2** | 3/3 | 140 | 140.000 (111.998) | 4.77 | 7.67 | 9.31 | 0.0% | 0 | 106.2 | 361.9 | 212.5m / 723.8Mi | 483.2m / 4565.2Mi | `50.0% / 50.0%` (1.00) |
| **K8s × 3** | 3/3 | 140 | 140.000 (111.997) | 4.89 | 7.84 | 10.48 | 0.0% | 0 | 67.8 | 368.2 | 203.5m / 1104.8Mi | 412.5m / 4950.5Mi | `33.33% / 33.33% / 33.33%` (1.00) |
| **K8s HPA** (S06, 1→2→3, 180s) | 1/1 | 140 | 140.006 (129.232) | 5.36 | 9.13 | 12.23 | 0.0% | 0 | 370.0* | 376.1 | 682.2m* / 693.4Mi | 1039.7m* / 4503.6Mi | `62.57% / 29.16% / 8.26%` (lifespan-proportional) |

*\*K8s HPA load-phase CPU average includes the JVM startup/JIT burst of newly spawned pods 2 and 3 during active 140 RPS traffic (peak `1448m` during cold pod JIT compilation).*

**Honest Findings at 140 RPS:**
- **CPU headroom scales cleanly:** Per-pod Gateway CPU drops from **`148.0m`** (74% of 200m request, above HPA target) → **`106.2m`** (-28.2%) → **`67.8m`** (-54.2%; steady Run 3: `57.3m`).
- **Latency does NOT improve with more K8s replicas:** Median P95 is `7.42ms` (×1), `7.67ms` (×2), and `7.84ms` (×3). Because K8s pods have no hard CPU limit on the single-node VM and Spring Cloud Gateway (Netty WebFlux) is non-blocking, adding replicas does not reduce P95 latency at 140 RPS; it trades `+~365Mi` RAM per replica for per-pod CPU headroom and high availability.
- **Docker Compose vs K8s at 140 RPS:** Compose Gateway hit higher tail latency (median P95 `27.07ms`, P99 `73.13ms`, Run 1 `70.59ms` with 6 dropped iterations) and higher CPU (`207.7m`) than K8s × 1 (P95 `7.42ms`, P99 `9.21ms`, `148.0m`), reflecting Compose's `0.50 CPU` hard limit and Eureka client-side load balancer overhead vs K8s direct Service DNS.

---

## 5. S06 + S21 — HPA Automatic Scale-Up & Scale-Down Proof

**HPA spec:** `minReplicas: 1`, `maxReplicas: 3`, target CPU utilization `70%` of `200m` (`140m`), `scaleUp.stabilizationWindowSeconds: 30`, `scaleDown.stabilizationWindowSeconds: 180`.
**Workload:** `mixed` 140 RPS × 180s (after 15s warm-up), followed by zero-load cooldown observation until `currentReplicas == 1`.

```mermaid
flowchart LR
    A["1 Gateway (t=0s, CPU 1%)"] --> B["140 RPS k6 load (t=15s)"]
    B --> C["2 Gateway (Ready t=84.2s, +69.2s)"]
    C --> D["3 Gateway (Ready t=159.2s, +144.2s)"]
    D --> E["Load stops (t=195.9s, CPU -> 2%)"]
    E --> F["1 Gateway (t=411.5s, +215.6s cooldown)"]
```

| Event | Timestamp (`t_sec`) | Elapsed | Replicas (`cur → des`) | HPA CPU Util |
|---|---:|---|---:|---:|
| Warm-up start | 0.0s | — | `1 → 1` | 1% |
| 140 RPS load start | 15.0s | `0.0s` (load) | `1 → 1` | 1% |
| CPU crosses 70% target | 50.5s | `+35.5s` (load) | `1 → 1` | 115% |
| HPA scale-up decision `1 → 2` | 67.0s | `+52.0s` (load) | `1 → 2` | 106% |
| **2 Gateway Pods Ready** | **84.2s** | **`+69.2s` (load)** | **`2 → 2`** | 104% |
| 2 Pods exceed 70% target | 130.1s | `+115.1s` (load) | `2 → 2` | 134% |
| HPA scale-up decision `2 → 3` | 141.6s | `+126.6s` (load) | `2 → 3` | 114% |
| **3 Gateway Pods Ready** | **159.2s** | **`+144.2s` (load)** | **`3 → 3`** | 86% |
| k6 load ends (`rc=0`, 0% err) | 195.9s | `0.0s` (cooldown) | `3 → 3` | 82% → 14% → 2% |
| HPA scale-down decision `3 → 1` | 400.5s | `+204.6s` (cooldown) | `3 → 1` | 3% |
| **1 Gateway Pod stabilized** | **411.5s** | **`+215.6s` (cooldown)** | **`1 → 1`** | 2% |

- **S21 Per-Pod Distribution during HPA (`25,277` routed requests total):**
  - `gateway-service-6fc49f97cd-tkwmk` (alive full 195.9s): **15,816 reqs (62.57%)**
  - `gateway-service-6fc49f97cd-tq7ps` (joined at `t=84.2s`): **7,372 reqs (29.16%)**
  - `gateway-service-6fc49f97cd-bpwnv` (joined at `t=159.2s`): **2,089 reqs (8.26%)**
  - Confirms newly scaled pods immediately receive live traffic as soon as their readiness probes pass.

---

## 6. S07 + S21 — Gateway Pod Failure & Recovery

**Workload:** `recovery` (`10 RPS × 180s`, 15s warm-up). One running Gateway pod was deleted via `kubectl delete pod --wait=true` at `t=+45s`.

| Configuration | Status | Deleted Pod | Pod Delete Duration | Deployment Recovery Duration | Total Measured Reqs | Failed Reqs | Failure Span* | Availability | P95 (ms) | S21 Pod Requests (Old / Surviving / New) |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| **K8s × 2** (HA) | **PASSED** | `gateway-...-jmw7x` | 2.71s | 10.67s | 1,801 | **1** | 1.0s | **99.9445%** | 10.52 | `jmw7x`: 187 (9.97%) / `tkwmk`: 991 (52.85%) / `tk6n2` (new): 697 (37.17%) |
| **K8s × 1** (Single Pod) | **THRESHOLD_FAILED** | `gateway-...-tkwmk` | 3.38s | 10.52s | 330† | **29** | 4.0s† | **91.2121%** | 5.80 | `tkwmk`: 374 (100%) / `kn87l` (new): 0† |

*\*`Failure Span` is `last_failed_timestamp - first_failed_timestamp + 1s`, NOT continuous downtime.*
*†In the 1-replica test, deleting the sole Gateway pod caused an outage exceeding k6's 5% `abortOnFail` error threshold, aborting k6 after 29 failures (`4.0s` span) while Kubernetes self-healed the replacement pod to Ready in `10.52s`.*

**Takeaway:** Running **≥ 2 Gateway replicas** reduces pod-loss impact from **91.21% availability (aborted SLA)** to **99.9445% availability (1 in-flight failure)** while Kubernetes replaces the terminated pod in `~10.7s` and immediately redistributes traffic to the replacement pod (`697` requests served).

---

## 7. Honest Limitations & Operational Risks Observed

1. **Single-node VM memory ceiling (`9.62 GiB`):** During an earlier un-restarted K8s × 3 run (prior to `k8s_scaling.py` hardening), `k3d-homecare-server-0` hit memory pressure (~`6.3 GiB` + host load), restarted, and changed container IP (`172.21.0.3 → 172.21.0.2`), causing `k3d-homecare-serverlb` EOF errors until cluster restart. Each additional Gateway pod consumes `~360 MiB` RAM; horizontal scaling on a single local VM is memory-bounded.
2. **Dataset minor delta:** K8s had `6/7/17` (categories/services/products) vs Compose `6/6/13` (both small single-page JSON payloads `<10 KB`).
3. **JVM GC difference:** Existing `local.yaml.in` uses `-XX:+UseSerialGC` for low-RAM K8s lab pods while `compose.app.yml` uses `-XX:+UseG1GC`.
4. **S21 `peak_prom` boundary:** During pod deletion/scale-down (S06/S07), requests handled between the last 5s Prometheus scrape and SIGTERM termination are not captured in `peak_prom`.
5. **Read-only scope:** Downstream services stayed at 1 replica; write-path scaling (`mixed_rw`) and distributed worker locking (`-WorkersVerified`) were explicitly out of scope for Phase 1.
