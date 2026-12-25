# Open-Model k6 Benchmark & Breakpoint Suite Design

## Intent & Why
Replace the closed-loop VU + `sleep(1)` k6 workload model in `docs/QA/performance/` with an open-model arrival-rate suite (`constant-arrival-rate` / `ramping-arrival-rate`), separate warm-up from measured metrics, tighten baseline/load SLOs to `< 1%` error rate, and add a flat step-up `breakpoint` scenario to pinpoint exact Max Sustainable RPS without coordinated omission.

## Approaches Considered
1. **Hybrid (keep legacy VU stages + add `breakpoint`/`arrival`)**: Backward-compatible with existing VU stages, but baseline/catalog/search/mixed would still suffer from coordinated omission (`sleep(1)`).
2. **Full Open-Model Arrival-Rate Suite (Selected)**: Remove `sleep(1)` across all scenarios, use `constant-arrival-rate` / `ramping-arrival-rate` with explicit `warmup` and `measure` k6 scenarios tagged `phase: warmup` / `phase: measure`.

## Key Design Decisions
- **Warm-up separation**: Read-only scenarios (except `smoke`) run a 15s `warmup` scenario (`5 req/s`, `tags: { phase: 'warmup' }`) before `measure` (`startTime: '15s'`, `tags: { phase: 'measure' }`). `smoke` skips warmup but still sets `tags: { phase: 'measure' }` so thresholds and `summarize.py` match uniformly.
- **Write scenarios (`booking`, `commerce`)**: Skip warmup (preserving fixture alignment), enforce `k8s`-only isolated guard, index safely via `fixtures[(__VU - 1) % fixtures.length]`, and bound `rate: 5`, `duration: '30s'`, `preAllocatedVUs: 5`, `maxVUs: 5` (<= 30 req/VU, well inside the 70-fixture budget).
- **Step-up `breakpoint` scenario**: Flat plateaus of `5s` ramp + `25s` hold across `10 -> 20 -> 30 -> 40 -> 50 -> 60 -> 80 -> 100 req/s` (`preAllocatedVUs: 40`, `maxVUs: 150`, mixed 3 catalog routes) with `delayAbortEval: '10s'` on `http_req_failed{phase:measure} < 0.05` and `http_req_duration{phase:measure} p(95) < 1000`.
- **Spike pre-allocation**: `spike` sets `preAllocatedVUs: 80`, `maxVUs: 120` to prevent `dropped_iterations` during the 5s burst to `80 req/s`.
- **Tighter SLOs**: `smoke`, `baseline`, `catalog`, `search`, `load`, `mixed`, `soak` enforce `http_req_failed{phase:measure} < 0.01`, `http_req_duration{phase:measure} p(95) < 1000`, `checks{phase:measure} > 0.99`. `stress`, `spike`, `breakpoint`, `autoscaling`, `recovery` enforce `rate < 0.05` and `p(95) < 1000` with `abortOnFail: true, delayAbortEval: '10s'`.
- **Aggregator (`summarize.py`)**: Prefer `{phase:measure}` sub-metrics when present (fallback to top-level metrics for legacy exports) and emit `dropped_iterations` in CSV output.
- **Results ledger (`docs/platform/performance-results.md`)**: Record only measured Docker Compose runs (Experiments A/B/D + `breakpoint` Max Sustainable RPS); keep k3d Experiments C/E/F/G as `NOT_RUN`.
