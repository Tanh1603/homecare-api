# HomeCare — Full-System User Journeys Implementation Plan

**Branch:** `homecare-api:test/full-system-user-journeys`  
**Design Spec:** `docs/superpowers/specs/2026-12-15-full-system-user-journeys-design.md`

## Execution Phases & Checkpoints

1. **Phase 2 — Live TEST Baseline (`homecare-e2e -Profile full`):**
   - Run `e2e/scripts/test_e2e_guards.ps1` (4/4).
   - Start `e2e.ps1 start -Profile full` (all 14 containers including `review-service`, `notification-service`, `ai-api`, `ai-worker`).
   - Run `e2e.ps1 seed` and baseline `e2e.ps1 run -Suite all` (15/15 baseline).
2. **Phases 3–5 — Extend `e2e/scripts/e2e_scenarios.py` (and `e2e/scripts/e2e_seed.py` / `base-seed.json` only if needed for weekly schedules/quote offering):**
   - Implement `J-B1` (fixed-price full lifecycle + CareRecord + Review + Notification + negative RBAC).
   - Implement `J-B2` (offer decline / cancellation + cross-customer 403).
   - Implement `J-B3` (survey/quotation + revised quotation reject/accept + obsolete rejection).
   - Implement `J-B4` (waiting-for-parts & resume).
   - Implement `J-C1` / `J-M1` (warranty downstream check after partial return + private media cross-tenant rejection).
   - Run all suites live against `homecare-e2e -Profile full`.
   - **Checkpoint 1:** Backend business coverage verified & Ponytail reviewed.
3. **Phase 6 — Organization & Admin Web QA (`homecare-web`):**
   - Run `pnpm.cmd test`, `pnpm.cmd lint`, `pnpm.cmd build`, and `pnpm.cmd test:e2e` (existing Playwright suite).
   - Classify each UI scenario honestly (`LIVE_PASS` / `MOCKED_PASS` / `FAIL` / `BLOCKED`).
4. **Phase 7 — Customer & Technician Mobile QA (`homecare-mobile`):**
   - Run `.\gradlew.bat test` (Customer + Technician unit tests), `.\gradlew.bat assembleCustomerDebug assembleTechnicianDebug`, and Compose instrumented tests on attached `emulator-5554` (`connectedCustomerDebugAndroidTest` / `connectedTechnicianDebugAndroidTest`).
   - **Checkpoint 2:** Web & Mobile UI evidence compiled and classified.
5. **Phase 8 — AI Agent User Journey Verification (`homecare-ai-agent`):**
   - Run deterministic TEST evaluation (`scripts/eval_live_test_gemini.py`, `AI_EVAL_RUN_LIVE_LLM=false`) against live `homecare-e2e` AFTER new booking/review/notification journeys exist!
   - Run full AI CI (`ruff check`, `ruff format --check`, `pyright`, `pytest -q`).
   - **Checkpoint 3:** Cross-actor integrated verification summary.
6. **Phases 9–10 — Regression, Cleanup, Reports & Checkpoint 4:**
   - Run `e2e.ps1 reset` (confirming only `homecare-e2e` is cleaned up, DEV untouched).
   - Run `seed/seed.ps1 validate`, `e2e/scripts/test_e2e_guards.ps1`, `git diff --check`, and `graphify update .`.
   - Update `docs/testing/business-flow-matrix.md`, `demo-runbook.md`, `ai-evaluation-report.md`, `release-readiness.md`, and add `docs/testing/full-system-user-journeys-report.md`.
   - Deliver Checkpoint 4 GO / NO-GO summary.
