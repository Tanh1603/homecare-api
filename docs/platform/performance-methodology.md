# Performance & Reliability Testing Methodology

## Safety & Isolation Guardrails

1. **Loopback-only targets:** `docs/QA/performance/scenarios.mjs` allows ONLY `http://127.0.0.1:8080/api/v1` (Compose) and `http://127.0.0.1:18080/api/v1` (k3d). Any cloud/Azure URL throws immediately.
2. **Write preflight:** `docs/QA/performance/run-performance.ps1 -AllowLocalWrites` requires `-Target k8s` and inspects `k3d-homecare` deployment `DB_URL` env vars to refuse execution if any service points to `neon.tech`, `supabase.co`, or `azure.com`.
3. **Zero paid LLM or payment calls:** Performance tests never invoke live Gemini/OpenAI endpoints, live VNPAY payment gateways, or live FCM pushes.

## Experiment Matrix

| ID | Target Configuration | Feature Flags | Purpose |
| --- | --- | --- | --- |
| **A** | Docker Compose baseline | Default (`quota=false`, `cache=false`) | Establish baseline latency & RPS |
| **B** | Docker Compose + Redis cache | `HOMECARE_CACHE_CATEGORIES=true` | Measure cache hit ratio & P95 delta on `/service-categories` |
| **C** | Docker Compose + DB audit | `db-audit.ps1 -CompareBookingPlan` | Compare `EXPLAIN (ANALYZE, BUFFERS)` before/after candidate indexes |
| **D** | Docker Compose + Resilience | `SPRING_PROFILES_ACTIVE=resilience`, `HOMECARE_QUOTA_ENABLED=true` | Verify 429 quota enforcement & circuit breaker isolation |
| **E** | Kubernetes k3d (1 replica) | `overlays/local` | Baseline single-pod k3d latency |
| **F** | Kubernetes k3d (2–3 fixed replicas) | `kubectl scale` | Verify load distribution & connection budget |
| **G** | Kubernetes k3d + Gateway HPA | `scale.ps1 -Service gateway -Action enable` | Measure scale-up duration & pod recovery duration |

## Execution Commands

```powershell
# Validate k6 scenario planner and summary aggregator (offline, fast)
Set-Location docs/QA/performance
node test.mjs
python -m unittest test_summary

# Run read-only baseline against local Compose
.\run-performance.ps1 -Scenario baseline -Target compose

# Run read-only suite against local k3d lab
.\run-performance.ps1 -Scenario all -Target k8s
```
