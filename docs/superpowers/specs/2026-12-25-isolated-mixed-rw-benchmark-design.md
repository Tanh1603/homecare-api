# Isolated Mixed Read/Write Benchmark Design (Option 1 — Local JWKS)

## 1. Environment Isolation
- Reuse existing `.env.test.example` (`HOMECARE_ENV=test`, network `homecare-test-shared`, gateway port `18081`, `postgres-test:15433` with 7 `*_test` DBs, `redis-test:16380` DB `/1`, `rabbitmq-test:15674` vhost `/test`, `e2e-jwks-test:18091` running `e2e/scripts/e2e_jwks_server.py`).
- Never modify `.env.dev`, DEV databases, or Azure DEV.
- Disable Firebase FCM (`FCM_CREDENTIALS_JSON=`, `FCM_CREDENTIALS_PATH=`), disable real VNPay refunds (`VNPAY_REFUND_ENABLED=false`), enable COD (`COMMERCE_COD_ENABLED=true`), and force `paymentMethod: "COD"` in all synthetic order payloads.

## 2. Mixed Read/Write Workload (`mixed_rw` & `breakpoint_rw`)
Exact 100-bucket deterministic weighted dispatch per iteration (open-model arrival-rate, no `sleep(1)`, 15s `warmup` excluded via `{phase:measure}`):
- **80% Read**:
  - 10% `GET /api/v1/service-categories`
  - 20% `GET /api/v1/services`
  - 10% `GET /api/v1/services/{serviceId}`
  - 10% `GET /api/v1/providers`
  - 10% `GET /api/v1/products`
  - 10% `GET /api/v1/products/{productId}`
  - 5% `GET /api/v1/bookings` (authenticated customer)
  - 5% `GET /api/v1/orders` (authenticated customer)
- **15% Write Booking**: `POST /api/v1/bookings` (authenticated customer, unique `Idempotency-Key` & `clientRequestId`, valid `serviceAddressId`, spread future `preferredStart` across customer/service pool).
- **5% Write Order**: `POST /api/v1/orders` (authenticated customer, unique `Idempotency-Key`, valid `shippingAddressId`, `paymentMethod: "COD"`, spread across seeded products with replenished stock).

## 3. Custom k6 Metrics & Error Taxonomy
- Separate infrastructure errors (`hc_infra_errors`: 5xx / timeout), business rejections (`hc_business_rejections`: 4xx except 429), and rate limiting (`hc_rate_limited`: 429).
- Track `hc_read_reqs`, `hc_write_reqs`, `hc_booking_created`, `hc_order_created`, and `dropped_iterations`.
- Only HTTP `201` with `success === true` counts toward `hc_booking_created` / `hc_order_created`.

## 4. Lifecycle CLI (`docs/QA/performance/bench.py`)
Single cross-platform Python 3 CLI (invocable from Linux bash or PowerShell 7):
- `preflight`: Verifies loopback target, `HOMECARE_ENV=test` (or isolated `k3d-homecare`), zero cloud DB URLs, empty FCM credentials, local JWKS URI, and COD enabled.
- `prepare`: Runs `e2e/scripts/e2e_seed.py` (idempotent) if needed, provisions 12 synthetic customers + addresses via Gateway + local JWKS, tops up test product stock in `commerce_test`, and emits gitignored `docs/QA/performance/fixtures.local.json`.
- `run`: Executes k6 scenario(s) (supporting `--runs N` for 3-run median) with optional Prometheus metrics snapshot.
- `verify`: Checks isolated PostgreSQL databases for negative inventory, duplicate idempotency/booking/order rows, invalid states, and reservation inconsistencies.
- `cleanup` / `reset`: Verifies `postgres-test` / `HOMECARE_ENV=test` identity, clears synthetic bookings/orders/allocations/outbox/idempotency records, restores inventory, flushes Redis DB `/1`, and purges RabbitMQ `/test` queues.
- `report`: Generates JSON, CSV, HTML, and Markdown summaries with commit SHA, sanitized config, machine specs, individual runs, medians, and integrity status.
