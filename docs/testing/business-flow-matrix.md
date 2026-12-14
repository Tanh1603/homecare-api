# HomeCare — Live Business Flow Verification Matrix

Last verified: **2026-12-14** on `homecare-api:feat/realistic-demo-dataset` (base `develop` @ `66143fa`).

## 1. Automated TEST / E2E Suite (`homecare-e2e`, `e2e/scripts/e2e_scenarios.py`)

Executed live against isolated `homecare-e2e` (`http://127.0.0.1:18080`, `base-seed.json`, local JWKS `18090`, followed by verified `e2e.ps1 reset` cleanup):

| # | Suite | Scenario | Result | Evidence |
|---|---|---|---|---|
| 1 | `security` | `unauthenticated_rejected_401` | PASS | HTTP 401 enforced |
| 2 | `security` | `suspended_user_rejected` | PASS | Suspended JWT rejected with HTTP 403 |
| 3 | `security` | `cross_customer_device_isolation` | PASS | Cross-customer device read blocked (HTTP 403) |
| 4 | `security` | `cross_tenant_org_product_isolation` | PASS | Cross-tenant org mutation blocked (HTTP 403) |
| 5 | `security` | `non_admin_blocked_from_admin_endpoints` | PASS | Non-admin blocked (HTTP 403) |
| 6 | `household` | `seeded_device_warranty_care_maintenance_reads` | PASS | `warranties=1, schedules=1, care=1` |
| 7 | `household` | `create_and_archive_disposable_device` | PASS | Created & archived disposable device |
| 8 | `commerce` | `cod_idempotent_create_and_cancel_restores_stock` | PASS | `idempotent=true`, stock `50 -> 48 -> 50` |
| 9 | `commerce` | `installable_product_blocks_cod` | PASS | COD with installation rejected (HTTP 409) |
| 10 | `commerce` | `cod_dispatch_deliver_return_receive_restock_manual_refund` | PASS | Full return + `PRIVATE_EVIDENCE` proof, stock `20 -> 19 -> 20`, `REFUNDED` |
| 11 | `commerce` | `cod_failed_delivery_resellable_and_damaged` | PASS | `RESELLABLE` stock `50 -> 50`, `DAMAGED` stock `50 -> 49` |
| 12 | `commerce` | `manual_refund_org_admin_403_and_admin_takeover` | PASS | `ORG_ADMIN` rejected `403`; `ORG_OWNER` claim (`v1`) → Global Admin `PERSONAL` takeover (`v2`) |
| 13 | `commerce` | `vnpay_checkout_generates_sandbox_url_and_cancels` | PASS | Signed `sandbox.vnpayment.vn` URL verified, no fake IPN |
| 14 | `booking` | `eligible_services_and_catalog_query` | PASS | Eligible offerings & org coverage verified |
| 15 | `ai-live` | `ai_api_ready_healthcheck` | PROFILE-SCOPED | Requires `-Profile ai`; not started under `-Profile core` |

## 2. Idempotent Demo Dataset & Journeys (`demo_seed.py` & `demo_journeys.py`)

Verified live across repeated runs (seed rerun `newlyCreatedProductsThisRun=0`; journeys rerun `totalJourneys=18, createdThisRun=0, reusedThisRun=18`):
- **Persisted entities:** `16` service categories, `9` organizations (HCM/HN/DN), `28` technicians with weekly schedules, `48` active & published service offerings with geographic coverage, `160` products with `160` finalized Media Service `PUBLIC_IMAGE` assets, `24` households, `72` appliances with warranties/care history/maintenance schedules.
- **18 idempotent business journeys:** `2` COD cancel-before-dispatch, `6` COD delivered + paid, `2` COD failed-delivery (`RESELLABLE` vs `DAMAGED`), `1` partial return (`unitKey`) with `ORG_ADMIN` `403` + `ORG_OWNER` claim → Global Admin (`PERSONAL`) takeover + `PRIVATE_EVIDENCE` + `REFUNDED`, `1` VNPay Sandbox URL check (`ipnSimulated=false`), and `6` fixed-price bookings with saved `serviceAddressId` and technician allocation.

## 3. Infrastructure & Guard Regression Tests

- `e2e/scripts/test_e2e_guards.ps1`: **4/4 PASS** (preflight target allowlist, custom EnvFile propagation, cleanup failure reporting, non-zero exit guard).
- `e2e/scripts/validate_demo_catalog.py`: **PASS (0 errors)** across `113` models, `10` categories, `25` brands, `160` products, `48` offerings, `68` `.test` identities.
- `docker/postgres/init-multiple-dbs.sh`: Fixed missing `CREATE EXTENSION IF NOT EXISTS unaccent;` on fresh Postgres databases (caught during live Vietnamese `/api/v1/services?q=...` search).
