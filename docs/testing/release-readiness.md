# HomeCare — Release Readiness Assessment

Last updated: **2026-12-14** (`homecare-api:feat/realistic-demo-dataset`, `homecare-ai-agent:dev`).

## 1. Ready & Verified (PR / Merge Scope)

- **Simplified 3-Environment Architecture:** `DEV` (dev/QA/thesis demo), `TEST` (`homecare-e2e` + Testcontainers + deterministic AI eval), `PROD` (separate). No duplicate `homecare-demo` Compose stack.
- **Frozen Realistic Demo Dataset (`v1.0.0`):** `113` models (`35` Firecrawl-verified public catalog + `78` synthetic demo), `10` categories, `25` brands, `16` service categories, `9` orgs, `28` techs, `48` offerings, `160` products with `11` self-generated PNGs (`validate_demo_catalog.py`: 0 errors).
- **Idempotent DEV Provisioning (`demo_seed.py`, `demo_journeys.py`):** Explicit loopback + `HOMECARE_DEV_SEED_APPROVED=true` guard, non-destructive, verified `0` duplicates and `18/18` journey reuse on rerun.
- **Expanded Live TEST/E2E Suite (`homecare-e2e`):** **14/14 core live scenarios PASS**, including `cod_failed_delivery_resellable_and_damaged` and `manual_refund_org_admin_403_and_admin_takeover`, plus **4/4** `test_e2e_guards.ps1` and verified `e2e.ps1 reset` cleanup.
- **Postgres `unaccent` Fix:** Added `CREATE EXTENSION IF NOT EXISTS unaccent;` to `docker/postgres/init-multiple-dbs.sh`, resolving `500 INTERNAL_ERROR` on Vietnamese `/api/v1/services?q=...` queries when Flyway is off.
- **AI Agent Verification (`homecare-ai-agent`):** Full CI green (`ruff`, `pyright` 0 errors, `pytest` 75 passed / 5 skipped), **20/20** deterministic TEST read-tool/security cases PASS, **5/6** live **Gemini `gemini-3.5-flash-lite`** turns PASS (0 UUID leaks, 0 writes).

## 2. Remaining Production Release Gates (Explicitly BLOCKED / Unverified)

The following gates are **NOT** satisfied by local TEST/DEMO runs and remain required before any production release:

1. **Dedicated Supabase E2E / Staging Auth & Storage (`BLOCKED`):** Local JWKS (`homecare-e2e`) verifies JWT/RBAC mechanics, not interactive Supabase Auth login, refresh tokens, or real Supabase Storage bucket policies.
2. **Real VNPay Sandbox IPN & Return URL (`BLOCKED`):** Automated suites verify signed checkout URL generation (`sandbox.vnpayment.vn`, `ipnSimulated=false`) only; live webhook IPN callback & order `PAID` settlement require a publicly reachable callback endpoint.
3. **Production-Compatible Flyway Migration Rehearsal (`BLOCKED`):** `compose.e2e.yml` boots with `FLYWAY_ENABLED=false` / `JPA_DDL_AUTO=update` for fast local functional E2E; full Flyway migration parity from baseline to head must be rehearsed against a clean Postgres instance before production deployment.
4. **Interactive Mobile/Web UI Walkthrough on DEV (`UNVERIFIED`):** Automated API/AI checks do not replace manual visual & interactive verification on `homecare-web` and `homecare-mobile` APK against DEV.
5. **Production Data Hygiene:** Never import synthetic `.test` accounts, demo orders, bookings, or reviews into PROD. Only curated reference/catalog data may be considered for a future authorized production import.
