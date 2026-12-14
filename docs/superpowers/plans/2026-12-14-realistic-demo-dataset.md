# HomeCare — Realistic Demo Dataset, Firecrawl Catalog Enrichment & Business Journey Generation (Simplified 3-Environment Plan)

> **Status:** Active implementation plan on `homecare-api:feat/realistic-demo-dataset` (cut from merged `develop` @ `66143fa`).
> **Architecture Simplification (Ponytail / KISS / YAGNI):**
> HomeCare uses **three logical environments only**:
> - **DEV:** development, manual QA, and thesis demonstration.
> - **TEST:** unit tests, Testcontainers integration tests, full-stack E2E (`homecare-e2e`), and automated AI evaluation.
> - **PROD:** future real-user deployment (never receives synthetic accounts or demo business history).
>
> **E2E** is a testing category inside **TEST**. **DEMO** is a **dataset**, not an independent Compose runtime environment.

## 1. Preserved Existing Infrastructure (Unchanged)

From merged API PR #33 (`66143fa`):
- `homecare-e2e` Compose project (`e2e/compose.e2e.yml`, `e2e/.env.e2e.example`)
- `e2e/scripts/preflight.ps1`, `e2e/scripts/e2e.ps1`, `e2e/scripts/test_e2e_guards.ps1`
- `e2e/scripts/e2e_seed.py`, `e2e/scripts/e2e_scenarios.py`, `e2e/fixtures/base-seed.json`
- Existing isolated ports (`15432/16379/15673/25672/18080/18000/18090`), volumes, local JWKS auth, and cleanup guards.

**Removed / Not Implemented:** `compose.demo.yml`, `.env.demo.example`, `demo.ps1`, dedicated `homecare-demo` Compose/Postgres/Redis/RabbitMQ/Supabase.

## 2. Dataset Separation

1. **Reference data:** reusable baseline Vietnam locations (`administrative-units/locations.json`) and canonical service categories.
2. **Deterministic TEST fixtures:** `e2e/fixtures/base-seed.json` (unchanged, never coupled to Firecrawl or DEV).
3. **Realistic DEV/demo catalog:** versioned Firecrawl snapshot `e2e/fixtures/demo/catalog-snapshot.json` (`113` models across `10` categories and `25` brands: `35` `VERIFIED_PUBLIC_CATALOG` + `78` `SYNTHETIC_DEMO` with full provenance; validated by `validate_demo_catalog.py`).
4. **Synthetic DEV/demo business data:** `e2e/fixtures/demo/demo-business-seed.json` (`16` service categories, `9` fictional Vietnamese orgs in HCM/HN/DN, `68` synthetic `.test` identities, `48` service offerings, `160` products with self-generated `demo-*.png` category illustrations, `24` households, `72` appliances).
5. **AI evaluation datasets:** controlled ground-truth deterministic tool/security evaluation against TEST (`homecare-e2e`) + real-model evaluation via **Gemini API (`gemini-2.5-flash`)** configured in `homecare-ai-agent/.env`, kept inside `homecare-ai-agent`.

## 3. Mandatory Correctness & Safety Rules

1. **Manual Refund Authorization:** Per `CommerceAccessPolicy.assertCanConfirmManualRefund()`, only Global Admin (`PERSONAL` mode) and `ORG_OWNER` are allowed. `ORG_ADMIN` must be explicitly verified as rejected with `403`. Never change RBAC to make demo seeding pass.
2. **Idempotent DEV Provisioning (`demo_seed.py` & `demo_journeys.py`):**
   - Explicitly validates approved target Gateway/Auth configuration (defaulting to DEV Gateway `http://127.0.0.1:8080` or explicitly approved target; refuses unknown/PROD hosts).
   - Never relaxes `preflight.ps1` E2E guards to allow DEV.
   - Never reuses destructive E2E reset on DEV and never auto-deletes DEV data.
   - Reruns verify persisted state first — never duplicate entities, never overwrite consumed inventory, active bookings, existing orders, or completed refunds.
3. **Media Lifecycle:** Upload & finalize self-generated local PNGs (`e2e/fixtures/demo/media/demo-*.png`) via Media Service (`PUBLIC_IMAGE`, 1:1 attachment per offering/product; `PRIVATE_EVIDENCE` for refund proof). Zero external hotlinking.
4. **Firecrawl Boundary:** Bounded one-time collection only; frozen JSON snapshot with provenance; never called at runtime or during E2E/CI.
5. **AI Agent Boundary:** Keep AI evaluation code in `homecare-ai-agent`. Use Gemini API (`LLM_BASE_URL` / `LLM_MODEL` / `LLM_API_KEY` from `homecare-ai-agent/.env`, not Ollama). Never use mutable DEV data as fixed automated regression ground truth.

## 4. Execution Order & Verification Gates

1. **Catalog & Fixtures (Done):** Firecrawl collection → `build_demo_fixtures.py` → `validate_demo_catalog.py` (0 errors) → frozen `catalog-snapshot.json`, `demo-business-seed.json`, and 11 `demo-*.png` assets.
2. **TEST / E2E Expansion:** Add `cod_failed_delivery_resellable_and_damaged` and `manual_refund_org_admin_403_and_admin_takeover` to `e2e/scripts/e2e_scenarios.py` (total **15** live scenarios); run `test_e2e_guards.ps1`, start `homecare-e2e`, run `e2e.ps1 seed` + `e2e.ps1 run -Suite all`, and `e2e.ps1 reset` (confirming DEV untouched).
3. **DEV Dataset Provisioner (`demo_seed.py` & `demo_journeys.py`):** Refactor to target explicitly approved DEV Gateway/Auth (with safe explicit target guard and non-destructive idempotency; no `homecare-demo` dependency) and verify idempotent execution against an approved live Gateway.
4. **AI Agent Evaluation (`homecare-ai-agent`):** Run deterministic tool/security evaluation against isolated `homecare-e2e` TEST stack + live real-model Gemini (`gemini-2.5-flash`) evaluation using `homecare-ai-agent/.env`, plus full `homecare-ai-agent` CI (`ruff`, `pyright`, `pytest`).
5. **Documentation & Final Gates:** Update `docs/testing/demo-runbook.md`, `business-flow-matrix.md`, `ai-evaluation-report.md`, and `release-readiness.md`; run final checks; commit cleanly; run `graphify update .`.
