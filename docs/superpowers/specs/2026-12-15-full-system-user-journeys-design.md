# HomeCare — Full-System User Journeys & Cross-Service Verification Design

**Branch:** `homecare-api:test/full-system-user-journeys` (cut from `develop` @ `51d5d7f`)  
**Sibling Baselines:** `homecare-ai-agent:dev` @ `7c91ba4`, `homecare-web:develop` @ `0d6a074`, `homecare-mobile:develop` @ `36c205c`  
**Date:** 2026-12-15

## 1. Environment & Isolation Invariants

- **Three logical environments only:** `DEV` (persistent dev + thesis demo, real Supabase Auth), `TEST` (isolated `homecare-e2e`, local JWKS `18090`, deterministic `base-seed.json`, disposable), `PROD` (real users only).
- **No new Compose stacks, repositories, test frameworks, or production schema changes.**
- **Coverage classification (never conflated):** `UNIT`, `INTEGRATION`, `LIVE_API`, `UI_MOCKED`, `UI_LIVE`, `EXTERNAL_INTEGRATION`, `UNVERIFIED`.

## 2. Current Coverage Audit (Baseline before Phase 2)

| Domain / Surface | Current Level | Verified Scope | Remaining Gaps for This Phase |
|---|---|---|---|
| Security & RBAC | `LIVE_API` | 5 scenarios (401, suspended 403, cross-customer, cross-tenant, non-admin) | Wrong-technician offer accept, cross-customer notification/review access |
| Household Devices & Warranties | `LIVE_API` + `INTEGRATION` | Seeded reads, create/archive | Downstream warranty revocation on partial return/refund + sibling warranty preservation + CareRecord/workmanship warranty after booking acceptance |
| Commerce COD & After-Sales | `LIVE_API` + `INTEGRATION` | Idempotent COD, cancel, installable blocks COD, dispatch/deliver, RESELLABLE/DAMAGED failed delivery, ORG_ADMIN 403 + Admin takeover manual refund, VNPay sandbox URL | Downstream Household warranty revocation check after partial refund + duplicate/replayed event safety |
| Booking B1–B4 & Technician Lifecycle | `INTEGRATION` + 1 `LIVE_API` | Eligible services query only in `e2e_scenarios.py`; rich Java `integrationTest` coverage | Live Gateway B1–B4: fixed-price booking -> offer accept -> work updates -> complete -> customer accept -> CareRecord; survey/quotation -> revised quotation -> obsolete rejection; decline/reassign/cancel; waiting-for-parts & resume |
| Notification Service | `UNIT` + `INTEGRATION` | Unit/IT only; **0** live Gateway E2E scenarios | Live event-driven notification persistence, unread count, mark read, cross-customer isolation (`notification-service` in `-Profile full`) |
| Review Service | `UNIT` + `INTEGRATION` | Unit/IT only; **0** live Gateway E2E scenarios | Live pre-completion rejection, post-completion eligibility, create review, duplicate protection, provider rating sync (`review-service` in `-Profile full`) |
| Media Service | `LIVE_API` | `PRIVATE_EVIDENCE` upload/confirm in refund flow | Public image access & cross-tenant private proof rejection |
| Organization & Admin Web | `UI_MOCKED` + `UNIT` | Vitest + 6 Playwright specs (`homecare-web/e2e/`) | Re-verify `pnpm test`, `pnpm lint`, `pnpm build`, `pnpm test:e2e`; classify mocked vs live honestly |
| Customer & Technician Mobile | `UNIT` + `UI_MOCKED` | 37 unit tests + 6 Compose `androidTest` specs; `emulator-5554` attached | Run unit tests, lint, both debug APKs (`customerDebug`, `technicianDebug`), and Compose instrumented tests on `emulator-5554` |
| AI Agent | `UNIT` + `LIVE_API` (deterministic `20/20`) + `EXTERNAL_INTEGRATION` (`5/6` Gemini) | `homecare-ai-agent:dev` @ `7c91ba4` (`eval_live_test_gemini.py` merged in PR #3) | Re-run deterministic TEST ground-truth evaluation after new booking/warranty/review journeys + full AI CI |

## 3. Planned Live Gateway User Journeys (Phases 3–5, `homecare-e2e -Profile full`)

Every scenario executes against isolated `homecare-e2e` (`http://127.0.0.1:18080`, local JWKS `18090`), uses bounded polling (never fixed sleeps) for async RabbitMQ/outbox transitions, and asserts real persisted state:

### J-B1: Fixed-Price Booking Full Lifecycle + CareRecord + Review + Notification
- **Actors:** `customerA` (`CUSTOMER`), `orgAOwner` (`ORG_OWNER`), `techA1` (`TECHNICIAN`), `techA2` (`TECHNICIAN` negative), `customerB` (`CUSTOMER` negative).
- **Entry & Transitions:**
  1. `customerA` creates saved address (if needed) + `POST /api/v1/bookings` (`FIXED` offering, `clientRequestId` idempotency verified via duplicate request returning same booking ID).
  2. Verify allocation (`ASSIGNED` / `PLANNED` or `OFFERED`); if `PLANNED`, org dispatches/assigns or transitions offer; verify `techA2` (wrong technician) and `orgAOwner` (dispatch staff) are rejected on `offer-accept` (`403`).
  3. Assigned technician `POST /offer-accept` -> `COMMITTED`; `POST /work-updates` (check-in / in-progress); `POST /complete`; `customerA` `POST /accept` -> `COMPLETED`.
  4. **Downstream assertions (bounded poll):**
     - Household `GET /api/v1/devices/{deviceId}/care-history` contains new care record.
     - Review `GET /api/v1/service-reviews/eligibility/{bookingId}` -> `eligible=true` (and was `false`/rejected before completion); `POST /api/v1/service-reviews` succeeds (`201`); duplicate review rejected (`409`); `customerB` rejected (`403`).
     - Notification `GET /api/v1/notifications` for `customerA` contains booking lifecycle notification; `GET /notifications/unread-count` > 0; `POST /notifications/{id}/read` marks read; `customerB` cannot mark/read `customerA`'s notification (`403`/`404`).

### J-B2: Booking Offer Decline, Cancellation & Allocation Release
- **Actors:** `customerA`, assigned technician, `customerB` (negative).
- **Transitions:** Create fixed-price booking -> assigned technician `POST /offer-decline` (or customer `POST /cancel` with `If-Match`) -> verify booking status and allocation released; verify `customerB` cannot cancel `customerA`'s booking (`403`).

### J-B3: Survey / Quotation-Required Booking + Revised Quotation + Obsolete Rejection
- **Actors:** `customerA`, `orgAOwner`, assigned technician.
- **Transitions:** Create quotation-required booking (`QUOTE_REQUIRED` offering) -> technician accepts & starts work -> `POST /revised-quotations` (Q1) -> `customerA` `POST /revised-quotations/{q1}/reject` -> technician issues Q2 -> verify obsolete Q1 cannot be accepted (`409`) -> `customerA` accepts Q2 -> complete & accept.

### J-B4: Waiting for Parts & Resume Workflow
- **Actors:** `customerA`, assigned technician / `orgAOwner`.
- **Transitions:** Active `IN_PROGRESS` booking -> `POST /waiting-for-parts` -> verify `WAITING_FOR_PARTS` status -> `POST /resume-from-parts` -> verify resumed state -> complete.

### J-C1: Commerce Partial Return + Downstream Household Warranty Revocation
- **Actors:** `customerA`, `orgAOwner`, `e2eAdmin`.
- **Transitions:** Order `qty=2` of warranty-bearing COD product -> dispatch -> `cod-deliver` -> poll Household `GET /api/v1/devices` / warranties (or linked warranty receipt) -> partial return of `unitKey={lineId}:1` -> approve -> receive (`RESELLABLE`) -> `ORG_ADMIN` rejected `403` -> `ORG_OWNER` claim -> Global Admin `PERSONAL` takeover -> `PRIVATE_EVIDENCE` proof -> `confirm-manual-refund` -> verify `REFUNDED`, stock restored by 1, and cross-tenant private proof access rejected (`403`).

### J-M1: Media Public vs Private Cross-Tenant Isolation
- **Actors:** `orgAOwner`, `orgBOwner`, `customerB`.
- **Transitions:** `orgAOwner` uploads `PRIVATE_EVIDENCE` -> `customerB` / `orgBOwner` attempting to access private media download URL is rejected (`403`/`404`).

## 4. Explicit External Blockers (Preserved Honestly)

- **Dedicated Supabase TEST Auth & Storage:** `BLOCKED` (local JWKS does not verify Supabase login/refresh/Storage RLS).
- **Real VNPay Sandbox IPN & Return URL:** `BLOCKED` (only signed checkout URL verified; no fake IPN).
- **Production-Compatible Flyway Migration Rehearsal:** `BLOCKED` (`compose.e2e.yml` runs with `FLYWAY_ENABLED=false` / `JPA_DDL_AUTO=update`).
- **Real FCM Push Delivery:** `BLOCKED` (database notification creation != FCM delivery).
