# HomeCare Release Readiness Assessment

**Date:** 2026-12-14
**Scope:** Full-System E2E Environment Isolation, Test Data Lifecycle, and AI Agent Completion across 4 independent Git repositories.

## 1. Repository State Snapshot

| Repository | Branch | HEAD | Working Tree | Changes in This Initiative |
|---|---|---|---|---|
| `homecare-api` | `test/e2e-environment-isolation` | (see run manifest) | Clean after commit | Isolated E2E Compose, `.env.e2e.example`, fail-closed `preflight.ps1`, `e2e.ps1`, synthetic fixtures, testing & readiness docs |
| `homecare-ai-agent` | `feat/ai-agent-completion` (from `dev` `f3c9877`) | `d06d1a7` | Clean | Read-only Commerce/COD/Returns & Maintenance Schedule clients/tools, 7-query thesis eval suite, PII/ID security tests |
| `homecare-web` | `develop` | `0d6a074` | Clean | Untouched (already includes merged COD & Manual Refund P1) |
| `homecare-mobile` | `develop` | `36c205c` | Clean | Untouched (already includes merged COD & durable checkout idempotency) |

## 2. Separate Readiness Verdicts

| Verdict Dimension | Status | Basis |
|---|---|---|
| **Environment Readiness (Isolated Local E2E Infrastructure)** | **READY** | Isolated `homecare-e2e` Docker Compose (`15432/16379/15673/25672/18080/18000`), fail-closed `preflight.ps1`, idempotent `seed` + run manifest (`e2e.ps1`), and fail-closed `reset` verified locally without touching DEV containers. |
| **Merge Readiness (`test/e2e-environment-isolation` & `feat/ai-agent-completion`)** | **READY FOR PR REVIEW** | All automated checks pass: `docker compose config -q`, `preflight.ps1` negative/positive guards, `e2e.ps1 seed` x2 idempotency, `e2e.ps1 run -Suite ai-agent` (`75 passed, 4 skipped`), `ruff`, `pyright`, and `git diff --check`. |
| **Production Release Readiness (Full-Stack Live E2E & External Gateways)** | **BLOCKED** | External staging prerequisites are not provisioned in this offline workspace (see Section 4). |

## 3. Mandatory 5-Scenario Safety Self-Review

1. **Running E2E while DEV Docker Compose (`5432/5672/6379`) is active:**
   - **Verified SAFE.** `e2e/compose.e2e.yml` uses project name `homecare-e2e`, dedicated volumes, and non-overlapping host ports (`15432`, `16379`, `15673`, `25672`, `18080`, `18000`). `preflight.ps1` rejects any default DEV port (`5432`, `6379`, `5672`, `8080`, `3000`).
2. **Accidentally pointing `.env.e2e` to DEV, DEMO, or PROD:**
   - **Verified SAFE (fail-closed).** `preflight.ps1` aborts with exit code 1 if `HOMECARE_ENV != E2E`, if `E2E_DB_NAME` does not end with `_e2e`, if `E2E_RABBITMQ_VHOST` is not `/homecare_e2e`, if `E2E_REDIS_DB != 15`, or if `E2E_SUPABASE_URL` matches any forbidden DEV/DEMO/PROD host. Verified empirically (`HOMECARE_ENV=DEV` -> exit 1; `HOMECARE_ENV=DEMO` -> `reset` refused exit 1).
3. **Accidentally running `e2e.ps1 reset` against a non-E2E environment:**
   - **Verified SAFE (fail-closed).** `reset` invokes `preflight.ps1 -ForCleanup` before touching any container or volume, and only targets `docker compose -p homecare-e2e -f compose.e2e.yml down -v`.
4. **Feature flags leaking `true` into production defaults:**
   - **Verified SAFE.** `COMMERCE_COD_ENABLED` and `COMMERCE_MANUAL_REFUND_CLAIM_ENABLED` remain default `false` in `services/commerce-service/src/main/resources/application.yml` and are enabled only inside `e2e/compose.e2e.yml` / `.env.e2e.example`.
5. **AI Agent leaking raw UUIDs, buyer PII, or executing unauthorized mutations:**
   - **Verified SAFE.** All 21 registered tools are strictly read-only; opaque actor-bound `ReferenceRegistry` blocks forged/cross-type refs before HTTP (`calls == 0`); buyer PII, staff IDs, and private proof keys are stripped prior to `ReadResult` recording.

## 4. Remaining Blockers Before Production Release

1. **Dedicated E2E Supabase Project:** Auth & Storage E2E currently requires a dedicated `homecare-e2e` Supabase project URL + test JWTs (never reuse DEV/DEMO/PROD Supabase).
2. **VNPay Sandbox Public Callback Tunnel:** Real VNPay Sandbox IPN/return E2E requires a staging/ngrok HTTPS callback URL registered with VNPay Sandbox merchant credentials.
3. **Full-Stack Containerized Smoke (`--profile full`) & Real-Model AI Eval:** Requires starting all Spring Boot services + PostgreSQL + RabbitMQ + Redis + Next.js + Ollama/LLM endpoint in CI or staging and running the 4 currently skipped integration tests in `homecare-ai-agent`.

## 5. Recommended Deployment & Rollback Order (When Unblocked)

1. Deploy `homecare-api` migrations & services with `COMMERCE_COD_ENABLED=false` and `COMMERCE_MANUAL_REFUND_CLAIM_ENABLED=false`.
2. Deploy `homecare-ai-agent` (read-only tools are backward-compatible with deployed Gateway endpoints).
3. Deploy `homecare-web` and `homecare-mobile` clients.
4. Enable `COMMERCE_COD_ENABLED=true` and `COMMERCE_MANUAL_REFUND_CLAIM_ENABLED=true` only after staging smoke passes.
5. **Rollback:** Disable feature flags first (preserving in-flight `PROCESSING_MANUAL` refund guards), then roll back application containers; never drop production schema columns in-place.
