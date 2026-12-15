# HomeCare — Release Readiness Assessment (PR #34)

Last updated: **2026-12-14** (`homecare-api:feat/realistic-demo-dataset`, `homecare-ai-agent:feat/ai-test-gemini-eval` @ `72ae7e4`).

## 1. Verified in PR #34 Scope

- **Clean 3-Environment Separation:** `DEV`, `TEST`, `PROD`. DEV/demo dataset moved to `seed/`; `e2e/` preserved purely as isolated TEST infrastructure.
- **Strict Provenance (`seed/catalog/catalog-snapshot.json`):** `35` `VERIFIED_PUBLIC_CATALOG` models with non-homepage `https://` URLs + `78` `SYNTHETIC_DEMO` models with `sourceUrl: null` (`validate_catalog.py`: 0 errors).
- **Real DEV Auth Separation & Target/Manifest Guards (`seed/scripts/seed_dev.py`, `demo_journeys.py`):** DEV requires `HOMECARE_DEV_SEED_APPROVED=true` + loopback `:8080` + real DEV Supabase Auth credentials (exits `BLOCKED` if missing; never trusts fake TEST `/e2e/token`). Manifests bound to `{environment, gatewayUrl, authMode, authIssuer, runtimeIdentity}`.
- **Crash-Recoverable Seed & Zero Broad Error Swallowing:** `seed/tests/test_seed_scripts.py` (`8/8` PASS) + new `seed-validate` job in `.github/workflows/ci.yml`.
- **Isolated TEST / E2E (`homecare-e2e`):** `14/14` core live Gateway scenarios PASS, `4/4` `test_e2e_guards.ps1` PASS, verified `e2e.ps1 reset` cleanup, plus `unaccent` fix in `docker/postgres/init-multiple-dbs.sh`.
- **AI Agent Evaluation (`homecare-ai-agent:feat/ai-test-gemini-eval`):** CI green (`ruff`, `pyright` 0 errors, `pytest` 75 passed / 5 skipped), `20/20` deterministic TEST tool checks PASS, `5/6` live `gemini-3.5-flash-lite` PASS (`GEMINI-06` timeout recorded as `FAIL`).

## 2. Explicit Blockers & Remaining Coverage (NOT Satisfied by PR #34)

1. **Dedicated Supabase TEST Auth & Storage (`BLOCKED`):** Local JWKS (`homecare-e2e`) does not verify real Supabase Auth login, refresh tokens, or Storage RLS policies.
2. **Real VNPay Sandbox IPN & Return URL (`BLOCKED`):** Only signed checkout URL generation (`sandbox.vnpayment.vn`, `ipnSimulated=false`) is verified; real IPN webhook settlement requires a publicly reachable callback endpoint.
3. **Production-Compatible Flyway Migration Parity (`BLOCKED`):** `e2e/compose.e2e.yml` uses `FLYWAY_ENABLED=false` / `JPA_DDL_AUTO=update`; full Flyway migration rehearsal from baseline to head is required before production deployment.
4. **Interactive DEV Seeding & Mobile/Web Verification (`BLOCKED / UNVERIFIED`):** Actual DEV seeding with real DEV Supabase credentials and interactive Customer Mobile, Technician Mobile, Organization Web, and Admin Web journeys have not yet been executed.
5. **Remaining Full-System Live Business Coverage (Next Phase `test/full-system-user-journeys`):** Booking lifecycle B1–B4, warranty revocation downstream assertions, notifications, and reviews are NOT yet covered by live E2E scenarios.
6. **Production Data Hygiene:** Never import synthetic `.test` accounts, demo orders, bookings, or reviews into PROD.
