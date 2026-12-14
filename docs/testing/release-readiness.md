# HomeCare Release Readiness Assessment

**Date:** 2026-12-14
**Scope:** Real Full-System E2E Environment, Idempotent Seed Provisioning, Live Gateway Business Scenarios, and Live AI Agent Integration across 4 independent Git repositories.

## 1. Repository State Snapshot

| Repository | Branch | HEAD | Working Tree | Changes in This Initiative |
|---|---|---|---|---|
| `homecare-api` | `test/e2e-environment-isolation` | (see final commit) | Clean | `.gitignore` fix tracking `.env.e2e.example`, hardened `preflight.ps1`, loopback-bound `compose.e2e.yml` + `e2e-jwks` RS256 server, real idempotent `e2e_seed.py`, live Gateway `e2e_scenarios.py`, upgraded `e2e.ps1` (`regression` vs `run`, strict exit codes `0/1/2`, retention lock), updated `docs/testing/*` |
| `homecare-ai-agent` | `feat/ai-agent-completion` (from `dev` `f3c9877`) | `9ff18aa` | Clean | 6 read-only Commerce/COD/Returns/Maintenance tools, 7-query thesis eval + security tests, `AI_TEST_REDIS_URL` support, and `test_live_e2e_gateway.py` |
| `homecare-web` | `develop` | `0d6a074` | Clean | Untouched (no changes required; points to E2E Gateway via native `NEXT_PUBLIC_*` / server env vars) |
| `homecare-mobile` | `develop` | `36c205c` | Clean | Untouched (no changes required; targets E2E Gateway via native Gradle `API_BASE_URL` build config) |

## 2. Four-Tier Readiness Verdicts (Explicitly Separated)

| Readiness Dimension | Verdict | Evidence / Basis |
|---|---|---|
| **1. Infrastructure Scaffold Readiness** | **READY** | `.env.e2e.example` tracked in Git, `compose.e2e.yml` validated (`docker compose config -q`), loopback port bindings (`127.0.0.1`), fail-closed `preflight.ps1` verified against DEV Supabase denylist (`ykmyjuontzgseaqcxqok`), spoofed VNPay hostname, and non-E2E envs. |
| **2. Environment Operational Readiness (Local Full-Stack)** | **READY** | All **14/14 containers** (`postgres`, `redis`, `rabbitmq`, `e2e-jwks`, `media`, `provider`, `household`, `commerce`, `booking`, `review`, `notification`, `gateway`, `ai-api`, `ai-worker`) built and reached `Healthy` from a fresh volume in `2m34s` alongside running DEV containers (`5432/5672/6379`). Real `e2e_seed.py` ran twice with identical persisted counts; `e2e_scenarios.py` passed **13/13** live Gateway scenarios; `homecare-ai-agent` passed **80/80** tests (0 skipped) against live E2E stack + Ollama `qwen3.5:9b`; `e2e.ps1 reset` removed only `homecare-e2e` resources while DEV containers remained untouched. |
| **3. Merge Readiness (`test/e2e-environment-isolation` & `feat/ai-agent-completion`)** | **READY FOR PR REVIEW** | All automated checks pass with strict CI exit codes (`PASS=0`, `FAIL=1`, `BLOCKED=2`). External suites (`external-supabase`, `external-vnpay`) accurately report `BLOCKED (exit=2)` instead of false `PASS`. |
| **4. Production Release Readiness (External Gateways & Staging)** | **BLOCKED** | Two external staging prerequisites are not provisioned in this local workspace (see Section 5). |

## 3. Startup Blockers Found & Resolved During Live Verification

1. **Docker Build Context (`compose.e2e.yml`):** `HOMECARE_AI_AGENT_DIR=../homecare-ai-agent` failed when resolved relative to `homecare-api/e2e/`. Fixed with `E2E_AI_BUILD_CONTEXT=../../homecare-ai-agent`.
2. **JVM Metaspace OOM (`household-service`):** `-XX:MaxMetaspaceSize=128m` caused `OutOfMemoryError: Metaspace` on startup. Fixed to `-Xms128m -Xmx384m -XX:MaxMetaspaceSize=256m`.
3. **Flyway Baseline Gap (`provider-service`):** Services lack a `V1` baseline Flyway migration (`V20261116_01` assumes `technician_allocations` exists). **Important distinction:**
   - **Local Functional E2E (`compose.e2e.yml`):** Bootstraps empty DBs via `FLYWAY_ENABLED=false` + `JPA_DDL_AUTO=update` (matching service defaults). This validates runtime API & business workflows, **not** Flyway DDL parity.
   - **Release Migration Verification:** Must still be verified separately against a Flyway-managed production-compatible schema (constraints, partial indexes, and data migrations). These two mechanisms are **not** equivalent.

### Current Live E2E Scenario Coverage (`e2e_scenarios.py`)

| Domain / Flow | Live E2E Coverage | Notes |
|---|---|---|
| Security / RBAC / Cross-Tenant | **Covered (5 scenarios)** | `401` unauth, suspended JWT, cross-customer device, cross-tenant org, non-admin |
| Household & Appliance | **Covered (2 scenarios)** | Seeded reads (warranty/schedule/care) + create/archive lifecycle |
| Commerce COD & Inventory | **Covered (3 scenarios)** | Idempotency + cancel stock restore, installable COD block, dispatch → COD deliver/collect |
| Return & Manual Refund | **Covered (in COD full flow)** | Approve (no premature restock) → Receive (`RESELLABLE` restock) → Claim → Confirm (`If-Match`) |
| Private Media Evidence | **Covered (in refund flow)** | Real `PRIVATE_EVIDENCE` upload/confirm + cross-customer `403/404` |
| VNPay Sandbox Checkout URL | **Covered (URL/signature)** | Real IPN/Return callback remains **BLOCKED** pending external credentials/tunnel |
| Booking B1–B4 & Reassignment | **Partial** | Eligible services covered; full B1–B4 / technician assignment / parts recovery deferred to Demo/Business API expansion |
| Notification & Review | **Not yet wired in live runner** | Covered by unit/regression suites; `e2e.ps1 run -Suite media|notification` reports `BLOCKED (exit=2)` |
| AI Agent Live Gateway & Ollama | **Covered (`80/80` pytest)** | Verified independently via `homecare-ai-agent` integration suite (`test_live_e2e_gateway.py` + Ollama `qwen3.5:9b`); `e2e_scenarios.py` checks `/ready` |
| Mobile / Web UI E2E | **Not verified in this run** | Requires interactive/Playwright/Espresso execution against E2E Gateway |
4. **Gateway Healthcheck Auth (`gateway-service`):** `/actuator/health` returns `401 Unauthorized` without JWT. Updated `compose.e2e.yml` healthcheck to `http://127.0.0.1:8080/api/v1/service-categories` (proving both Gateway and downstream routing).
5. **AI Agent Container Bootstrap (`ai-api` / `ai-worker`):** Required `LLM_ALLOW_REMOTE=true` for `host.docker.internal:11434` and idempotent `Base.metadata.create_all` bootstrap on fresh `ai_agent_db`.

## 4. Mandatory 5-Scenario Safety Self-Review

1. **DEV & E2E coexistence:** Verified live — DEV `postgres:5432`, `rabbitmq:5672/15672`, `redis:6379` stayed UP and untouched throughout `start`, `seed`, `run`, and `reset` of all 14 `homecare-e2e` containers.
2. **Non-E2E Supabase protection:** Verified live — `preflight.ps1` explicitly blocks DEV/shared Supabase project ref `ykmyjuontzgseaqcxqok` (exit 1) and rejects unknown project refs not in `E2E_ALLOWED_SUPABASE_PROJECT_IDS`.
3. **VNPay hostname spoofing protection:** Verified live — `preflight.ps1` uses `[Uri]` host equality (`sandbox.vnpayment.vn`), rejecting `https://sandbox.vnpayment.vn.attacker.test/pay` (exit 1).
4. **Feature flag isolation:** `COMMERCE_COD_ENABLED` and `COMMERCE_MANUAL_REFUND_CLAIM_ENABLED` remain `false` by default in `services/commerce-service/src/main/resources/application.yml` and are passed through env only in E2E.
5. **AI Agent data boundaries:** Verified live against `http://127.0.0.1:18080` — 21/21 tools are read-only, opaque refs block forged/cross-type access before HTTP, and raw UUIDs + buyer PII + staff IDs + private proof keys never leak.

## 5. Remaining External Blockers (Before Production Release)

1. **Dedicated E2E Supabase Project (`external-supabase` -> `BLOCKED`, exit 2):** Only the shared DEV/HomeCare Supabase project (`ykmyjuontzgseaqcxqok`) currently exists in the organization. Provisioning a separate `homecare-e2e` Supabase project and adding its ref to `E2E_ALLOWED_SUPABASE_PROJECT_IDS` is required for live Supabase Auth/Storage E2E.
2. **Real VNPay Sandbox Public Callback (`external-vnpay` -> `BLOCKED`, exit 2):** Local E2E verified signed VNPay sandbox URL generation (`https://sandbox.vnpayment.vn/paymentv2/vpcpay.html` + `vnp_SecureHash`), but real external VNPay IPN/Return callbacks require registered sandbox merchant credentials and a public HTTPS callback URL.
