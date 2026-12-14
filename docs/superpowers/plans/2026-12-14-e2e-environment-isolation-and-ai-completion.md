# HomeCare — Master Implementation Plan: Full-System E2E Environment, Test Data Lifecycle & AI Agent Completion

> **Date:** 2026-12-14
> **Central E2E Repository:** `homecare-api` (branch `test/e2e-environment-isolation`, base `4138f68`)
> **Sibling Repositories:**
> - `homecare-mobile` (`develop` `36c205c`) — no branch unless config/test changes required
> - `homecare-web` (`develop` `0d6a074`) — no branch unless config/test changes required
> - `homecare-ai-agent` (`dev` `f3c9877`) — separate feature branch `feat/ai-agent-completion` after core infrastructure & API E2E gates pass

## Phase 0 Audit Classification Summary

| Component | Status | Finding & Minimal Action |
|---|---|---|
| `homecare-api/compose.infra.yml` & `compose.app.yml` | **CONFIGURE / EXTEND** | Hardcoded `container_name:`, shared external network `homecare-shared`, fixed DEV ports (`5432/6379/5672/8080`). Create isolated `homecare-api/e2e/compose.e2e.yml` (`name: homecare-e2e`, no `container_name`, isolated bridge network, non-colliding host ports `15432/16379/15673/18080/18000`, `ai_agent_db` included in `POSTGRES_MULTIPLE_DATABASES`, `MEDIA_LOCAL_FALLBACK_ENABLED=true`). |
| `homecare-api/docker/postgres/init-multiple-dbs.sh` | **REUSE** | Already accepts `POSTGRES_MULTIPLE_DATABASES` comma-separated list; reuse directly in `compose.e2e.yml` with `ai_agent_db` appended. |
| `homecare-api` Flyway & Testcontainers ITs | **REUSE** | Commerce, Household, Booking, Provider already have PostgreSQL/RabbitMQ Testcontainers ITs; preserve and extend via E2E scenarios. |
| `homecare-web` Next.js env (`NEXT_PUBLIC_API_BASE_URL`, `NEXT_PUBLIC_SUPABASE_URL`) | **CONFIGURE** | Document DEV/TEST/E2E/DEMO/PROD matrix; runner injects explicit E2E env vars rather than assuming `.env.e2e` auto-load. |
| `homecare-mobile` Gradle `resolveConfig` (`API_BASE_URL`, `SUPABASE_URL`) | **REUSE / CONFIGURE** | `app/build.gradle.kts` already resolves env vars -> `.env` -> Gradle properties -> fallback. Document E2E override (`API_BASE_URL=http://10.0.2.2:18080/api/v1/`) without adding extra flavor dimensions. |
| `homecare-ai-agent` (`dev` `f3c9877`) | **EXTEND (Phase 8)** | Has `household` (devices, care history, warranties), `provider` (search, eligible), `booking` (requests, quotations, bookings, payments), `review` (eligibility, reviews). **Missing:** `maintenance_schedules` read tool, `commerce` read tools (products, part compatibility, orders + COD status, returns + refund status), and deterministic evaluation dataset. |
| External Integrations (VNPay Sandbox, Supabase Cloud, FCM) | **BLOCKED (external)** | Local machine has no public VNPay Sandbox IPN callback tunnel or dedicated E2E Supabase project; preflight detects and marks external-dependent suites `BLOCKED` while running all isolated E2E suites cleanly. |

## Work Packages & Verification Gates

### WP1 — Phase 1: Environment Isolation & Cross-Repo Config Standardization (`homecare-api/e2e/` + `docs/testing/`)
- **Files:**
  - `homecare-api/e2e/compose.e2e.yml` — isolated disposable Compose stack (Postgres 17, Redis 7, RabbitMQ 4.0, 9 Spring Boot services + AI API/Worker profile, zero `container_name`, dedicated bridge network, non-colliding host ports, `COMMERCE_COD_ENABLED=true`, `COMMERCE_MANUAL_REFUND_CLAIM_ENABLED=true`, `MEDIA_LOCAL_FALLBACK_ENABLED=true`).
  - `homecare-api/e2e/.env.e2e.example` — non-secret E2E configuration template with sibling repo relative paths (`HOMECARE_MOBILE_DIR=../homecare-mobile`, etc.).
  - `homecare-api/e2e/.gitignore` — ignore `.env.e2e`, `reports/*`, `*.log`, `*.png`, `*.sql`, `*.tmp`, tokens.
  - `homecare-api/e2e/scripts/preflight.ps1` — fail-closed safety preflight validating `HOMECARE_ENV=E2E`, Compose project `homecare-e2e`, non-DEV/non-PROD DB/Redis/RabbitMQ/Gateway targets, never printing secrets.
  - `homecare-api/docs/testing/infrastructure-audit.md` & `environment-matrix.md` — full 4-repo audit, configuration precedence, secret handling, startup/rollback runbooks.
- **Verification:** `docker compose -f e2e/compose.e2e.yml --env-file e2e/.env.e2e.example config` exits 0; preflight unit tests prove fail-closed rejection of `DEV`/`DEMO`/`PROD`/ambiguous targets and acceptance of valid `E2E` targets.

### WP2 — Phase 2 & 3: Unified Seed, Test Data Lifecycle Runner & Safe Cleanup (`homecare-api/e2e/`)
- **Files:**
  - `homecare-api/e2e/fixtures/base-seed.json` — deterministic synthetic Base Seed manifest (identities, orgs, categories, services, products, households, relative-date schedule offsets, media fixtures).
  - `homecare-api/e2e/scripts/e2e.ps1` — single lightweight runner supporting `preflight`, `start`, `seed`, `run --suite <name>`, `report`, `reset`, generating unique `E2E_RUN_ID`, recording all 4 repo Git SHAs + dirty-tree status in `e2e/reports/<runId>/manifest.json`, enforcing fail-closed cleanup ownership checks (refuses unknown/DEV/DEMO/PROD targets; PASS stops & removes only `homecare-e2e` project resources; FAIL preserves evidence before optional cleanup).
  - `homecare-api/e2e/README.md` & `homecare-api/docs/testing/e2e-runbook.md` (covering seed guide, cleanup policy, test account matrix, business flow matrix).
- **Verification:** Dry-run & automated PowerShell Pester/assertion test verifying: (1) preflight rejects DEV/PROD/missing env, (2) reset rejects non-E2E Compose project / wrong DB port, (3) manifest captures all 4 repo SHAs + dirty flags without leaking secrets, (4) seed idempotency guard.

### WP3 — Phase 4–6: Full-System Business E2E Scenarios & Reproducibility Gate
- **Files:**
  - `homecare-api/e2e/scenarios/suites.json` & `homecare-api/e2e/scripts/run-suites.ps1` — executable scenario runner for Suites A–L (Auth/RBAC, Admin/Org, Provider/Availability, Booking B1–B4, Parts, Commerce/VNPay, COD, Return/Refund/Warranty, Household, Media, Notification/Review, Reliability) with explicit `PASS / FAIL / BLOCKED / NOT_APPLICABLE` reporting per scenario.
  - `homecare-api/docs/testing/business-flow-matrix.md` — complete inventory of all HomeCare flows with authoritative test mapping (reusing existing Testcontainers ITs + API E2E + Mobile/Web UI tests).
- **Verification:** Execute isolated `compose.e2e.yml` validation + `homecare-api` full test/integrationTest/bootJar verification + document external blockers (`VNPay Sandbox public callback`, `dedicated E2E Supabase project`) honestly as `BLOCKED`.

### WP4 — Phase 7 & 8: AI Agent Readiness Audit & Completion (`homecare-ai-agent`, branch `feat/ai-agent-completion`)
- **Files (on `homecare-ai-agent` branch `feat/ai-agent-completion` cut from `dev` `f3c9877`):**
  - `src/homecare_ai/clients/homecare/commerce.py` — typed read-only HTTPX client (`search_products`, `check_part_compatibility`, `list_orders`, `get_order`, `list_order_returns`) reusing `HomeCareGatewayClient`.
  - `src/homecare_ai/clients/homecare/household.py` — add `list_maintenance_schedules(device_id, page, size)` calling existing `GET /api/v1/devices/{deviceId}/maintenance-schedules`.
  - `src/homecare_ai/tools/references.py` — add `ResourceType.PRODUCT`, `ResourceType.ORDER`, `ResourceType.ORDER_RETURN`.
  - `src/homecare_ai/tools/commerce.py` — read-only model-facing tools (`search_products`, `check_part_compatibility`, `list_my_orders`, `get_order_details`, `list_order_returns`) with opaque refs, strict input validation, zero raw UUID/PII leakage, and COD + manual refund status projection.
  - `src/homecare_ai/tools/household.py` — add `get_maintenance_schedules(ctx, device_ref, page, size)`.
  - `src/homecare_ai/tools/toolsets.py` & `clients/homecare/client.py` — register `commerce` client & `COMMERCE_TOOLS` in `all_reads` and `commerce_reads`.
  - `tests/unit/test_commerce_tools.py` & `tests/unit/test_ai_eval_dataset.py` — TDD unit, security (cross-customer/inaccessible ref rejection, prompt-injection safety, no unauthorized mutations), and deterministic ground-truth evaluation suite covering all 7 thesis queries!
  - `homecare-api/docs/testing/ai-capability-matrix.md` & `ai-evaluation-report.md`.
- **Verification:** `pytest -q`, `ruff check src tests`, `pyright` all exit 0 in `homecare-ai-agent`.

### WP5 — Phase 9 & 10: Demo Dataset, Review Checkpoints & Final Release Readiness
- **Files:**
  - `homecare-api/e2e/fixtures/demo-seed.json` & `homecare-api/docs/testing/demo-runbook.md` (stable DEMO dataset & thesis demonstration runbook, completely isolated from disposable E2E cleanup, zero plaintext passwords).
  - `homecare-api/docs/testing/release-readiness.md` (separating Environment Readiness, Merge Readiness, and Production Release Readiness verdicts + remaining blockers).
- **Verification:** `git diff --check` across all touched repos, `graphify update .`, full self-review of mandatory 5 safety scenarios.
