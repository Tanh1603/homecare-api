# Performance & Reliability Results Ledger

> **Policy:** Only measured, reproducible results are recorded here. No benchmark numbers are fabricated.

## Automated Offline Verification (Executed on `feat/platform-engineering`)

| Check | Command | Status | Evidence |
| --- | --- | --- | --- |
| k6 scenario safety guard (`scenarios.mjs`) | `node docs/QA/performance/test.mjs` | `PASS` | Rejects `azure` / unknown targets; enforces loopback-only URLs |
| k6 summary aggregator (`summarize.py`) | `python -m unittest test_summary` | `PASS` | 2/2 unit tests passed |
| Write preflight script syntax (`run-performance.ps1`) | PowerShell AST parser | `PASS` | 0 parse errors; blocks cloud DB URLs on `-AllowLocalWrites` |

## Live Benchmark Matrix (Requires Local Runtime Stack + k6 Binary)

| Experiment | Target | Status | P50 / P95 / P99 | Error Rate | Notes |
| --- | --- | --- | --- | --- | --- |
| **A — Compose Baseline** | `127.0.0.1:8080` | `NOT_RUN` | — | — | Run `.\dev.ps1 full` then `.\docs\QA\performance\run-performance.ps1 -Scenario baseline -Target compose` |
| **B — Compose + Redis Cache** | `127.0.0.1:8080` | `NOT_RUN` | — | — | Enable `HOMECARE_CACHE_CATEGORIES=true` and compare `catalog` scenario |
| **C — DB Query Plan Compare** | `k3d-homecare` | `NOT_RUN` | — | — | Run `.\deploy\kubernetes\db-audit.ps1 -CompareBookingPlan` |
| **D — Compose + Resilience & Quota** | `127.0.0.1:8080` | `NOT_RUN` | — | — | Enable `SPRING_PROFILES_ACTIVE=resilience` + `HOMECARE_QUOTA_ENABLED=true` |
| **E — k3d Single Replica** | `127.0.0.1:18080` | `NOT_RUN` | — | — | Requires active `k3d-homecare` cluster |
| **F — k3d Fixed Replicas** | `127.0.0.1:18080` | `NOT_RUN` | — | — | Requires active `k3d-homecare` cluster |
| **G — k3d Gateway HPA & Recovery** | `127.0.0.1:18080` | `NOT_RUN` | — | — | Run `.\deploy\kubernetes\scale.ps1 -Service gateway -Action recovery` |
