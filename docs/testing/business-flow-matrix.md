# HomeCare — Live Business Flow Verification Matrix (PR #34)

Last updated: **2026-12-14** on `homecare-api:feat/realistic-demo-dataset`.

## 1. Evidence Separation Summary

| Dimension | Status | Actual Evidence |
|---|---|---|
| Dataset fixture counts (`seed/`) | VERIFIED (static) | `113` models (`35` public + `78` synthetic), `16` svc cats, `9` orgs, `68` identities, `48` offerings, `160` products, `24` households, `72` devices (`validate_catalog.py`: 0 errors) |
| Seed script guards, repeatability & crash recovery (`seed/tests/`) | VERIFIED (unit) | `8/8` tests PASS (`test_seed_scripts.py`): invalid provenance, unsafe targets, manifest mismatch, consumed-stock preservation, interrupted seed recovery, unexpected 500 propagation |
| Actual TEST persisted entities (`homecare-e2e`, `base-seed.json`) | VERIFIED (live) | `orgs=2, techs=2, offerings=3, products=5, households=2, devices=2` (disposed cleanly by `e2e.ps1 reset`) |
| Actual DEV persisted entities (`seed_dev.py` -> DEV `:8080`) | **BLOCKED** | Requires real DEV Supabase Auth credentials (`DEV_SUPABASE_SERVICE_ROLE_KEY`, etc.) and running DEV stack; never faked with TEST JWTs |
| Interactive DEV authentication | **BLOCKED** | Local JWKS (`/e2e/token`) is TEST-only and not equivalent to interactive Supabase DEV login |
| Live Gateway TEST scenarios (`homecare-e2e`) | VERIFIED (`14/14` core) | See table below (`ai-live` requires `-Profile ai`) |
| AI deterministic evaluation (`homecare-e2e`) | VERIFIED (`20/20`) | `homecare-ai-agent:feat/ai-test-gemini-eval` @ `72ae7e4` (`0` raw UUID leaks) |
| AI real-model evaluation (`gemini-3.5-flash-lite`) | PARTIAL (`5/6`) | `5` PASS, `1` FAIL (`GEMINI-06` `ModelTimeoutError` preserved as `FAIL`) |
| Full-system user journeys (Mobile/Web UI, Booking B1–B4, warranty revocation, notifications, reviews) | **NOT YET EXECUTED** | Deferred to next phase `test/full-system-user-journeys` |

## 2. Live Gateway TEST Scenarios (`e2e/scripts/e2e_scenarios.py` on `homecare-e2e`)

| # | Suite | Scenario | Result | Evidence |
|---|---|---|---|---|
| 1 | `security` | `unauthenticated_rejected_401` | PASS | HTTP 401 enforced |
| 2 | `security` | `suspended_user_rejected` | PASS | Suspended JWT rejected (HTTP 403) |
| 3 | `security` | `cross_customer_device_isolation` | PASS | Cross-customer device read blocked (HTTP 403) |
| 4 | `security` | `cross_tenant_org_product_isolation` | PASS | Cross-tenant org mutation blocked (HTTP 403) |
| 5 | `security` | `non_admin_blocked_from_admin_endpoints` | PASS | Non-admin blocked (HTTP 403) |
| 6 | `household` | `seeded_device_warranty_care_maintenance_reads` | PASS | `warranties=1, schedules=1, care=1` |
| 7 | `household` | `create_and_archive_disposable_device` | PASS | Created & archived disposable device |
| 8 | `commerce` | `cod_idempotent_create_and_cancel_restores_stock` | PASS | `idempotent=true`, stock `50 -> 48 -> 50` |
| 9 | `commerce` | `installable_product_blocks_cod` | PASS | COD with installation rejected (HTTP 409) |
| 10 | `commerce` | `cod_dispatch_deliver_return_receive_restock_manual_refund` | PASS | Full return + `PRIVATE_EVIDENCE`, stock `20 -> 19 -> 20`, `REFUNDED` |
| 11 | `commerce` | `cod_failed_delivery_resellable_and_damaged` | PASS | `RESELLABLE` stock `50 -> 50`, `DAMAGED` stock `50 -> 49` |
| 12 | `commerce` | `manual_refund_org_admin_403_and_admin_takeover` | PASS | `ORG_ADMIN` rejected `403`; `ORG_OWNER` claim (`v1`) → Global Admin `PERSONAL` takeover (`v2`) |
| 13 | `commerce` | `vnpay_checkout_generates_sandbox_url_and_cancels` | PASS | Signed `sandbox.vnpayment.vn` URL verified (`ipnSimulated=false`) |
| 14 | `booking` | `eligible_services_and_catalog_query` | PASS | Eligible offerings & org coverage verified |
| 15 | `ai-live` | `ai_api_ready_healthcheck` | PROFILE-SCOPED | Requires `-Profile ai`; not started under `-Profile core` |

## 3. Explicitly Unexecuted Flows (Not Claimed Verified)

The following business flows are **NOT** yet covered by live Gateway E2E scenarios and are scoped to `test/full-system-user-journeys`:
- Booking lifecycle B1–B4 (technician accept/decline, on-site diagnosis, quotation revision, completion)
- Warranty revocation downstream assertions after full/partial refund
- Notification delivery & deep-link routing
- Post-completion service review submission & eligibility
- Interactive Customer Mobile, Technician Mobile, Organization Web, and Admin Web UI walkthroughs
