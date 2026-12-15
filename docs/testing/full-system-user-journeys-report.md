# HomeCare — Full-System User Journeys Verification Report

**Phase:** `test/full-system-user-journeys`  
**Date:** 2026-12-15  
**Repositories & Baselines:**
- `homecare-api`: `test/full-system-user-journeys` (from `develop` @ `51d5d7f`, PR #34 merged)
- `homecare-ai-agent`: `dev` @ `7c91ba4` (PR #3 merged, clean)
- `homecare-web`: `test/full-system-user-journeys` (from `develop` @ `0d6a074`)
- `homecare-mobile`: `test/full-system-user-journeys` (from `develop` @ `36c205c`, PR #23 merged)

## 1. Real Defects Discovered & Fixed in This Phase

1. **`docker/postgres/init-multiple-dbs.sh` CRLF line endings on Windows:** Fresh `homecare-e2e` Postgres bootstrap failed with exit `126` (`/bin/sh^M: bad interpreter`). Fixed by converting to LF and adding `.gitattributes` (`*.sh text eol=lf`).
2. **`e2e/scripts/e2e_seed.py` weekly schedule schema drift:** `e2e_seed.py` was posting legacy `{"rules": [...]}` and silently swallowing HTTP 400. Fixed to send `UpsertWeeklyScheduleRequest` (`timezone`, `effectiveFrom`, `intervals` Mon–Sun 08:00–12:00 & 13:00–18:00) without error swallowing, enabling real live technician allocation in TEST.

## 2. Live TEST Full-Stack E2E Matrix (`homecare-e2e -Profile full`, 14 Containers — 19/19 PASS)

Executed against `http://127.0.0.1:18080` (`e2e-jwks` `18090`, `ai-api` `18000`, `base-seed.json`), followed by verified `e2e.ps1 reset` (`CLEANUP OK`, DEV untouched):

| ID | Suite | Scenario | Actor(s) | Classification | Result | Verified Assertions & Evidence |
|---|---|---|---|---|---|---|
| `FS-01` | `security` | `unauthenticated_rejected_401` | Anonymous | `LIVE_API` | PASS | HTTP 401 enforced |
| `FS-02` | `security` | `suspended_user_rejected` | `suspendedUser` | `LIVE_API` | PASS | Suspended JWT rejected (HTTP 403) |
| `FS-03` | `security` | `cross_customer_device_isolation` | `customerB` -> `customerA` | `LIVE_API` | PASS | Cross-customer device read blocked (HTTP 403) |
| `FS-04` | `security` | `cross_tenant_org_product_isolation` | `ownerB` -> `orgA` | `LIVE_API` | PASS | Cross-tenant mutation blocked (HTTP 403) |
| `FS-05` | `security` | `non_admin_blocked_from_admin_endpoints` | `customerA` | `LIVE_API` | PASS | Non-admin blocked (HTTP 403) |
| `FS-06` | `household` | `seeded_device_warranty_care_maintenance_reads` | `customerA` | `LIVE_API` | PASS | Device warranties, schedules, care history queried |
| `FS-07` | `household` | `create_and_archive_disposable_device` | `customerA` | `LIVE_API` | PASS | Disposable device created & archived |
| `FS-08` | `commerce` | `cod_idempotent_create_and_cancel_restores_stock` | `customerA` | `LIVE_API` | PASS | `idempotent=true`, stock `46 -> 44 -> 46` |
| `FS-09` | `commerce` | `installable_product_blocks_cod` | `customerA` | `LIVE_API` | PASS | COD with installation rejected (HTTP 409) |
| `FS-10` | `commerce` | `cod_dispatch_deliver_return_receive_restock_manual_refund` | `customerA`, `ownerA` | `LIVE_API` | PASS | Full return + `PRIVATE_EVIDENCE`, stock `20 -> 19 -> 20`, `REFUNDED` |
| `FS-11` | `commerce` | `cod_failed_delivery_resellable_and_damaged` | `customerA`, `ownerA` | `LIVE_API` | PASS | `RESELLABLE` `46 -> 46`, `DAMAGED` `46 -> 45` |
| `FS-12` | `commerce` | `manual_refund_org_admin_403_and_admin_takeover` | `ownerA2`, `ownerA`, `admin` | `LIVE_API` | PASS | `ORG_ADMIN` rejected `403`, `ORG_OWNER` claim `v1` -> Admin `PERSONAL` takeover `v2` |
| `FS-13` | `commerce` | `vnpay_checkout_generates_sandbox_url_and_cancels` | `customerA` | `LIVE_API` | PASS | Signed `sandbox.vnpayment.vn` URL verified (`ipnSimulated=false`) |
| `FS-14` | `booking` | `eligible_services_and_catalog_query` | `customerA` | `LIVE_API` | PASS | Eligible offering returned for `orgA` |
| `FS-15` | `booking` | `fixed_booking_full_lifecycle_care_review_and_notification` | `customerA`, `ownerA`, `techA1`, `techA2`, `customerB` | `LIVE_API` | PASS | Idempotent create -> `ownerA`/`techA2` `offer-accept` 403 -> `techA1` accept (`COMMITTED`) -> `IN_PROGRESS` -> D-11.2 work-evidence PNG -> `complete` -> `customerA` `accept` (`ACCEPTED`) -> Household `CareRecord` (`4 -> 5`) -> Review pre-complete rejected, post-complete 201, dup 409, cross-customer 403 -> Notification (`20` persisted, mark read, cross-customer 403/404) |
| `FS-16` | `booking` | `cancel_and_cross_customer_isolation` | `customerA`, `customerB` | `LIVE_API` | PASS | `customerB` cancel rejected 403; `customerA` cancel -> `CANCELLED` |
| `FS-17` | `booking` | `waiting_for_parts_and_resume_lifecycle` | `customerA`, `ownerA`, `techA1` | `LIVE_API` | PASS | `COMMITTED -> IN_PROGRESS -> WAITING_FOR_PARTS -> IN_PROGRESS` (resumed by `ownerA`; `techA1` resume rejected 403) |
| `FS-18` | `media` | `private_evidence_cross_tenant_rejected` | `ownerA`, `ownerB`, `customerB` | `LIVE_API` | PASS | Cross-customer & cross-org reads of `PRIVATE_EVIDENCE` blocked (`403`/`404`) |
| `FS-19` | `ai-live` | `ai_api_ready_healthcheck` | System | `LIVE_API` | PASS | `ai-api /ready` returned `{"status": "ready"}` |

## 3. Web, Mobile & AI Verification Summary (Checkpoints 2 & 3)

| Surface | Gate / Suite | Classification | Actual Executed Result |
|---|---|---|---|
| **Web (`homecare-web` @ `0d6a074`)** | Node unit tests (`pnpm.cmd test`) | `UNIT` | **9/9 PASS** |
| **Web** | Vitest component/logic tests (`pnpm.cmd test`) | `UNIT` | **49/49 files, 169/169 tests PASS** |
| **Web** | ESLint (`pnpm.cmd lint`) | `UNIT` | **PASS (0 errors)** |
| **Web** | Next.js 16 production build (`pnpm.cmd build`) | `UNIT` | **PASS (27/27 routes, 0 TS errors)** |
| **Web** | Playwright (`pnpm.cmd test:e2e`, 13 tests) | `UI_LIVE` / `UI_MOCKED` | **11 PASS, 2 SKIPPED, 0 FAIL** (`37.6s`): **4 LIVE_PASS** against DEV Gateway `:8080` + Supabase (`portal-flows.spec.ts`, `deep-org-admin-flows.spec.ts`), **7 MOCKED_PASS**, **2 SKIPPED** (`v01-service-core.spec.ts` gated by `WEB_LIVE_E2E=1`) |
| **Mobile (`homecare-mobile` @ `36c205c` + branch fixes)** | Unit tests (`.\gradlew.bat test`) | `UNIT` | **PASS** (Customer + Technician unit suites) |
| **Mobile** | Debug APK builds (`assembleCustomerDebug assembleTechnicianDebug`) | `UNIT` | **PASS** (both APKs built; NOT counted as UI E2E) |
| **Mobile** | Compose instrumented tests (`connectedCustomerDebugAndroidTest` on `emulator-5554` API 37 + `adb reverse tcp:8080`) | `UI_LIVE` / `UI_MOCKED` | **30/30 PASS, 0 FAIL** (`3m22s`): includes real login & navigation (`MobileUiFlowsInstrumentedTest`), household/appliance + preview-verified service booking + commerce cart/checkout + notifications (`CustomerDeepFlowsTest`), plus 27 Compose UI tests |
| **AI Agent (`homecare-ai-agent` @ `7c91ba4`)** | Deterministic TEST ground-truth (`eval_live_test_gemini.py`, `AI_EVAL_RUN_LIVE_LLM=false`) | `LIVE_API` | **20/20 PASS** (`0` raw UUID leaks; live model `SKIPPED` by default) |
| **AI Agent** | Full AI CI (`ruff check`, `ruff format --check`, `pyright`, `pytest -q`) | `UNIT` | **PASS** (`73` files formatted, `0` pyright errors, **83 passed, 5 skipped**) |

## 4. Remaining External Blockers & Deferrals

1. **Dedicated Supabase TEST Auth & Storage (`BLOCKED`):** Local JWKS verifies JWT/RBAC mechanics, not real Supabase Auth login/refresh or Storage RLS.
2. **Real VNPay Sandbox IPN & Return URL (`BLOCKED`):** Public HTTPS callback required; only signed checkout URL generation verified.
3. **Production-Compatible Flyway Migration Rehearsal (`BLOCKED`):** `compose.e2e.yml` uses `FLYWAY_ENABLED=false` / `JPA_DDL_AUTO=update`.
4. **Real FCM Push Delivery (`BLOCKED`):** Persisted notifications verified in `notification-service`; real FCM push requires device tokens & Firebase credentials.

## 5. Checkpoint 4 — GO / NO-GO Decision for `test/performance-load-testing` (k6)

**CONDITIONAL GO for `test/performance-load-testing` (backend API k6 phase):**
- **GO** for backend API performance/load testing against isolated `homecare-e2e`: all **19/19** live full-stack Gateway business journeys, **20/20** AI deterministic tool checks, **14/14** seed tests, **4/4** E2E guards, Web unit/build (**169/169**) & Playwright (**11/11 active PASS**, including **4/4 live DEV Portal**), Mobile unit & Customer Compose instrumented (**30/30 PASS** on `emulator-5554` against live DEV BE), and AI CI (**83/83**) are **GREEN**.
- **NO-GO for Production Release** until the 4 external release blockers (Supabase TEST Auth/Storage, VNPay Sandbox IPN, Flyway migration parity, and real FCM push delivery) are cleared.
# HomeCare — Full-System User Journeys Verification Report

**Phase:** `test/full-system-user-journeys`  
**Date:** 2026-12-15  
**Repositories & Baselines:**
- `homecare-api`: `test/full-system-user-journeys` (from `develop` @ `51d5d7f`, PR #34 merged)
- `homecare-ai-agent`: `dev` @ `7c91ba4` (PR #3 merged, clean)
- `homecare-web`: `develop` @ `0d6a074` (clean)
- `homecare-mobile`: `develop` @ `36c205c` (PR #23 merged, clean)

## 1. Real Defects Discovered & Fixed in This Phase

1. **`docker/postgres/init-multiple-dbs.sh` CRLF line endings on Windows:** Fresh `homecare-e2e` Postgres bootstrap failed with exit `126` (`/bin/sh^M: bad interpreter`). Fixed by converting to LF and adding `.gitattributes` (`*.sh text eol=lf`).
2. **`e2e/scripts/e2e_seed.py` weekly schedule schema drift:** `e2e_seed.py` was posting legacy `{"rules": [...]}` and silently swallowing HTTP 400. Fixed to send `UpsertWeeklyScheduleRequest` (`timezone`, `effectiveFrom`, `intervals` Mon–Sun 08:00–12:00 & 13:00–18:00) without error swallowing, enabling real live technician allocation in TEST.

## 2. Live TEST Full-Stack E2E Matrix (`homecare-e2e -Profile full`, 14 Containers — 19/19 PASS)

Executed against `http://127.0.0.1:18080` (`e2e-jwks` `18090`, `ai-api` `18000`, `base-seed.json`), followed by verified `e2e.ps1 reset` (`CLEANUP OK`, DEV untouched):

| ID | Suite | Scenario | Actor(s) | Classification | Result | Verified Assertions & Evidence |
|---|---|---|---|---|---|---|
| `FS-01` | `security` | `unauthenticated_rejected_401` | Anonymous | `LIVE_API` | PASS | HTTP 401 enforced |
| `FS-02` | `security` | `suspended_user_rejected` | `suspendedUser` | `LIVE_API` | PASS | Suspended JWT rejected (HTTP 403) |
| `FS-03` | `security` | `cross_customer_device_isolation` | `customerB` -> `customerA` | `LIVE_API` | PASS | Cross-customer device read blocked (HTTP 403) |
| `FS-04` | `security` | `cross_tenant_org_product_isolation` | `ownerB` -> `orgA` | `LIVE_API` | PASS | Cross-tenant mutation blocked (HTTP 403) |
| `FS-05` | `security` | `non_admin_blocked_from_admin_endpoints` | `customerA` | `LIVE_API` | PASS | Non-admin blocked (HTTP 403) |
| `FS-06` | `household` | `seeded_device_warranty_care_maintenance_reads` | `customerA` | `LIVE_API` | PASS | Device warranties, schedules, care history queried |
| `FS-07` | `household` | `create_and_archive_disposable_device` | `customerA` | `LIVE_API` | PASS | Disposable device created & archived |
| `FS-08` | `commerce` | `cod_idempotent_create_and_cancel_restores_stock` | `customerA` | `LIVE_API` | PASS | `idempotent=true`, stock `46 -> 44 -> 46` |
| `FS-09` | `commerce` | `installable_product_blocks_cod` | `customerA` | `LIVE_API` | PASS | COD with installation rejected (HTTP 409) |
| `FS-10` | `commerce` | `cod_dispatch_deliver_return_receive_restock_manual_refund` | `customerA`, `ownerA` | `LIVE_API` | PASS | Full return + `PRIVATE_EVIDENCE`, stock `20 -> 19 -> 20`, `REFUNDED` |
| `FS-11` | `commerce` | `cod_failed_delivery_resellable_and_damaged` | `customerA`, `ownerA` | `LIVE_API` | PASS | `RESELLABLE` `46 -> 46`, `DAMAGED` `46 -> 45` |
| `FS-12` | `commerce` | `manual_refund_org_admin_403_and_admin_takeover` | `ownerA2`, `ownerA`, `admin` | `LIVE_API` | PASS | `ORG_ADMIN` rejected `403`, `ORG_OWNER` claim `v1` -> Admin `PERSONAL` takeover `v2` |
| `FS-13` | `commerce` | `vnpay_checkout_generates_sandbox_url_and_cancels` | `customerA` | `LIVE_API` | PASS | Signed `sandbox.vnpayment.vn` URL verified (`ipnSimulated=false`) |
| `FS-14` | `booking` | `eligible_services_and_catalog_query` | `customerA` | `LIVE_API` | PASS | Eligible offering returned for `orgA` |
| `FS-15` | `booking` | `fixed_booking_full_lifecycle_care_review_and_notification` | `customerA`, `ownerA`, `techA1`, `techA2`, `customerB` | `LIVE_API` | PASS | Idempotent create -> `ownerA`/`techA2` `offer-accept` 403 -> `techA1` accept (`COMMITTED`) -> `IN_PROGRESS` -> D-11.2 work-evidence PNG -> `complete` -> `customerA` `accept` (`ACCEPTED`) -> Household `CareRecord` (`4 -> 5`) -> Review pre-complete rejected, post-complete 201, dup 409, cross-customer 403 -> Notification (`20` persisted, mark read, cross-customer 403/404) |
| `FS-16` | `booking` | `cancel_and_cross_customer_isolation` | `customerA`, `customerB` | `LIVE_API` | PASS | `customerB` cancel rejected 403; `customerA` cancel -> `CANCELLED` |
| `FS-17` | `booking` | `waiting_for_parts_and_resume_lifecycle` | `customerA`, `ownerA`, `techA1` | `LIVE_API` | PASS | `COMMITTED -> IN_PROGRESS -> WAITING_FOR_PARTS -> IN_PROGRESS` (resumed by `ownerA`; `techA1` resume rejected 403) |
| `FS-18` | `media` | `private_evidence_cross_tenant_rejected` | `ownerA`, `ownerB`, `customerB` | `LIVE_API` | PASS | Cross-customer & cross-org reads of `PRIVATE_EVIDENCE` blocked (`403`/`404`) |
| `FS-19` | `ai-live` | `ai_api_ready_healthcheck` | System | `LIVE_API` | PASS | `ai-api /ready` returned `{"status": "ready"}` |

## 3. Web, Mobile & AI Verification Summary (Checkpoints 2 & 3)

| Surface | Gate / Suite | Classification | Actual Executed Result |
|---|---|---|---|
| **Web (`homecare-web` @ `0d6a074`)** | Node unit tests (`pnpm.cmd test`) | `UNIT` | **9/9 PASS** |
| **Web** | Vitest component/logic tests (`pnpm.cmd test`) | `UNIT` | **49/49 files, 169/169 tests PASS** |
| **Web** | ESLint (`pnpm.cmd lint`) | `UNIT` | **PASS (0 errors)** |
| **Web** | Next.js 16 production build (`pnpm.cmd build`) | `UNIT` | **PASS (27/27 routes, 0 TS errors)** |
| **Web** | Playwright (`pnpm.cmd test:e2e`, 13 tests) | `UI_MOCKED` / `BLOCKED` | **7 MOCKED_PASS**, **2 SKIPPED**, **4 FAIL/BLOCKED** (`GATEWAY_UNAVAILABLE` 502 on live DEV Supabase + `:8080` specs `deep-org-admin-flows.spec.ts`, `portal-flows.spec.ts`) |
| **Mobile (`homecare-mobile` @ `36c205c`)** | Unit tests (`.\gradlew.bat test`) | `UNIT` | **PASS** (Customer + Technician unit suites) |
| **Mobile** | Debug APK builds (`assembleCustomerDebug assembleTechnicianDebug`) | `UNIT` | **PASS** (both APKs built; NOT counted as UI E2E) |
| **Mobile** | Compose instrumented tests (`connectedCustomerDebugAndroidTest` on `emulator-5554` API 37) | `UI_MOCKED` / `FAIL` | **24/30 PASS, 6 FAIL** (`CommerceCartCheckoutComposeTest` 1 copy-assertion drift after `UNKNOWN` cleanup, `CustomerSecondaryScreensUiTest` 1 profile text drift, `CustomerHomeHeaderUiTest` 1 scroll timeout, `CustomerDeepFlowsTest` 2 live-session touch/text failures, 1 other) |
| **AI Agent (`homecare-ai-agent` @ `7c91ba4`)** | Deterministic TEST ground-truth (`eval_live_test_gemini.py`, `AI_EVAL_RUN_LIVE_LLM=false`) | `LIVE_API` | **20/20 PASS** (`0` raw UUID leaks; live model `SKIPPED` by default) |
| **AI Agent** | Full AI CI (`ruff check`, `ruff format --check`, `pyright`, `pytest -q`) | `UNIT` | **PASS** (`73` files formatted, `0` pyright errors, **83 passed, 5 skipped**) |

## 4. Remaining External Blockers & Deferrals

1. **Dedicated Supabase TEST Auth & Storage (`BLOCKED`):** Local JWKS verifies JWT/RBAC mechanics, not real Supabase Auth login/refresh or Storage RLS.
2. **Real VNPay Sandbox IPN & Return URL (`BLOCKED`):** Public HTTPS callback required; only signed checkout URL generation verified.
3. **Production-Compatible Flyway Migration Rehearsal (`BLOCKED`):** `compose.e2e.yml` uses `FLYWAY_ENABLED=false` / `JPA_DDL_AUTO=update`.
4. **Real FCM Push Delivery (`BLOCKED`):** Persisted notifications verified in `notification-service`; real FCM push requires device tokens & Firebase credentials.
5. **Mobile Instrumented Test Drift (6/30 on `emulator-5554`) & Live Web Portal Flows (4/13 requiring running DEV Gateway + Supabase):** Recorded honestly as `FAIL` / `BLOCKED` (follow-up on dedicated `homecare-mobile` / `homecare-web` QA branches if desired).

## 5. Checkpoint 4 — GO / NO-GO Decision for `test/performance-load-testing` (k6)

**CONDITIONAL GO for `test/performance-load-testing` (backend API k6 phase):**
- **GO** for backend API performance/load testing against isolated `homecare-e2e`: all **19/19** live full-stack Gateway business journeys (Security, Household, Commerce COD/Returns/Refunds, Booking B1/B2/B4, CareRecord, Review, Notification, Media, AI Ready), **20/20** AI deterministic tool checks, **14/14** seed tests, **4/4** E2E guards, Web unit/build (**169/169**), and AI CI (**83/83**) are **GREEN**.
- **NO-GO for Production Release** until the 4 external release blockers (Supabase TEST Auth/Storage, VNPay Sandbox IPN, Flyway migration parity, and live DEV/Mobile/Web manual QA) are cleared.
