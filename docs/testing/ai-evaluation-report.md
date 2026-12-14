# HomeCare AI Agent Evaluation Report

**Date:** 2026-12-14
**Repository / Commit:** `homecare-ai-agent` (`feat/ai-agent-completion` @ `9ff18aa`, base `dev` @ `f3c9877`)

## 1. Automated Verification Summary (Live Stack + Ollama `qwen3.5:9b`)

| Gate | Command / Target | Result | Details |
|---|---|---|---|
| Full Pytest (Unit + Deterministic Eval + Real Postgres/RabbitMQ/Redis + Live Ollama `qwen3.5:9b` + Live E2E Gateway) | `.\.venv\Scripts\python.exe -m pytest -q` against `homecare-e2e` (`127.0.0.1:15432/ai_test`, `15673`, `16379`, `18080`, `18090`, Ollama `11434`) | **PASS (80/80, 0 skipped)** | `80 passed in 22.18s` — resolved all 4 previously skipped integration tests + new live E2E Gateway test |
| Deterministic Offline Unit + Eval Baseline | `.\.venv\Scripts\python.exe -m pytest -q` (without external env vars) | **PASS (75/75)** | 5 integration tests opt-in skipped cleanly when live stack env vars are unset |
| Linter | `.\.venv\Scripts\ruff.exe check src tests` | **PASS** | `All checks passed!` |
| Type Check (source + new tests) | `.\.venv\Scripts\pyright.exe src tests\unit\test_commerce_and_maintenance_tools.py tests\unit\test_ai_eval_suite.py tests\integration\test_live_e2e_gateway.py` | **PASS** | `0 errors, 0 warnings` (2 pre-existing unrelated `_env_file` pyright issues remain in `tests/integration/test_model_streaming.py` & `test_run_backends.py`) |

## 2. Deterministic Ground-Truth Thesis Query Coverage (7/7 PASS)

Tested in `tests/unit/test_ai_eval_suite.py::test_seven_thesis_queries_grounded_evidence_accuracy`:

| # | Query Intent | Tools Exercised | Ground-Truth Assertion | UUID Leak Check | Result |
|---|---|---|---|---|---|
| Q1 | Thiết bị máy lạnh phòng khách còn bảo hành không? | `get_my_devices` → `check_warranty` | Renders `2027-01-15` + non-approval warranty disclaimer | 0 raw UUIDs | **PASS** |
| Q2 | Lần bảo dưỡng gần nhất của thiết bị này là khi nào? | `get_care_history` | Renders `2026-06-20T03:00:00Z` | 0 raw UUIDs | **PASS** |
| Q3 | Có đơn vị/dịch vụ phù hợp khu vực cho máy lạnh không? | `find_eligible_providers` | Renders `Điện Lạnh Sài Gòn` with `ConfirmedArea` | 0 raw UUIDs | **PASS** |
| Q4 | Linh kiện nào tương thích với model thiết bị của tôi? | `search_products` → `check_part_compatibility` | Renders `COMPATIBLE` for `Daikin FTKB25` | 0 raw UUIDs | **PASS** |
| Q5 | Đơn hàng COD của tôi đã giao chưa? | `list_my_orders` → `get_order_details` | Renders `COD`, `UNPAID`, `dispatchedAt` | 0 raw UUIDs | **PASS** |
| Q6 | Yêu cầu trả hàng và hoàn tiền của tôi đang ở trạng thái nào? | `list_order_returns` | Renders `PROCESSING_MANUAL`, `900000` | 0 raw UUIDs | **PASS** |
| Q7 | Khi nào tôi cần bảo dưỡng định kỳ tiếp theo? | `get_maintenance_schedules` | Renders `2026-12-20`, `DUE_SOON` | 0 raw UUIDs | **PASS** |

## 3. Live E2E Gateway & Real-Model Integration Verification

- **Live E2E Gateway (`tests/integration/test_live_e2e_gateway.py`):** **PASS** — executed `get_my_devices`, `get_device_details`, `check_warranty`, `get_care_history`, `get_maintenance_schedules`, `find_eligible_providers`, `search_products`, `check_part_compatibility`, `list_my_orders`, `get_order_details`, and `list_order_returns` against the live `homecare-e2e` Gateway (`http://127.0.0.1:18080`) using real RS256 JWTs for seeded `customerA`; verified authoritative backend data, zero raw UUID leakage, and zero buyer PII leakage (`sub`, shipping address stripped).
- **Real-Model Streaming (`tests/integration/test_model_streaming.py` & `test_run_backends.py`):** **PASS** — executed live against local Ollama `qwen3.5:9b` (`127.0.0.1:11434/v1`) + isolated E2E PostgreSQL (`127.0.0.1:15432/ai_test`) + E2E RabbitMQ (`127.0.0.1:15673`) + E2E Redis (`127.0.0.1:16379/0`).
  - Operational note: Cold-loading `qwen3.5:9b` into RAM on the first call exceeded the 90s timeout; once warm, all 80 tests completed in `22.18s`. Also, `test_real_postgres_rabbit_redis_duplicate_delivery_and_replay` requires pausing the live `ai-worker` container so the test can assert duplicate-delivery queueing directly on `ai.runs`.
