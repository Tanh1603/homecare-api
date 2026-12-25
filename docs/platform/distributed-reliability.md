# Distributed Reliability, Idempotency & Scale-Readiness Audit

HomeCare services are designed for **at-least-once delivery with idempotent effects** (never claiming exactly-once network delivery). Every scheduled worker, outbox relay, and concurrency boundary was audited from source code before allowing horizontal autoscaling.

## 1. Concurrency & Idempotency Primitives Audited

| Service | Worker / Operation | Locking / Idempotency Mechanism | Existing Automated Proof |
| --- | --- | --- | --- |
| `gateway-service` | Stateless routing, JWT validation, Redis rate limiting | Stateless; shared atomic Redis Lua script (`RateLimitFilter`) | `GatewayLoadBalancerRoutingTest`, `RateLimitFilterTest` |
| `booking-service` | `BookingOutboxRelayWorker`, `BookingAcceptanceTimerWorker`, `DisputeSlaWorker`, `ServiceRequestTtlWorker`, `WarrantyClaimSlaWorker` | `FOR UPDATE SKIP LOCKED` in repositories + `@Version` optimistic locking + `Idempotency-Key` ledger (`IdempotencyService`) | `BookingAuthorizationAndOutboxPostgresIT`, `ExecutionAcceptanceDisputePostgresIT`, `BookingOfferConcurrencyPostgresIT`, `QuotationConcurrencyPostgresIT`, `BookingPaymentPostgresIT` |
| `commerce-service` | `CommerceOutboxRelayWorker`, `UnpaidOrderExpiryJob`, VNPAY IPN, COD checkout | `FOR UPDATE SKIP LOCKED` on outbox; `PESSIMISTIC_WRITE` row lock on `Order` and inventory updates + idempotent status guard | `CodConcurrencyPostgresIT`, `CommerceV02MigrationAndBrokerPostgresRabbitIT` |
| `provider-service` | `OrganizationOutboxRelayWorker`, `CredentialExpiryWorker`, `ScheduleMaterializationWorker`, Technician Allocation | `FOR UPDATE SKIP LOCKED` on outbox & credentials; `PESSIMISTIC_WRITE` on technician/allocation (`intentId` ledger); **note:** set `SCHEDULE_STARTUP_RECOVERY_ENABLED=false` on scaled replicas | `CredentialExpiryPostgresIT`, `ProviderAllocationConcurrencyPostgresIT`, `ProviderPostgresConcurrencyIT`, `TechnicianRecurringSchedulePostgresIT` |
| `household-service` | `HouseholdOutboxRelayWorker`, `MaintenanceReminderWorker`, Device & Address mutations | `FOR UPDATE SKIP LOCKED` on outbox & maintenance schedules; `PESSIMISTIC_WRITE` + `@Version` ETag on devices/warranties | `AddressBookPostgresConcurrencyIT`, `HouseholdBrokerRoutingPostgresAndRabbitIT`, `DeviceCareHistoryPostgresIT` |
| `review-service` | `ReviewOutboxRelayWorker`, Rating aggregation | `FOR UPDATE SKIP LOCKED` on outbox; `PESSIMISTIC_WRITE` on `ReviewRatingAggregate` | `ReviewLifecycleAndSyncPostgresIT`, `ReviewPostgresIT` |
| `notification-service` | `DomainEventConsumer` | RabbitMQ DLQ + DB deduplication / delivery status tracking | `NotificationPostgresAndRabbitDlqIT` |
| `media-service` | `MediaCleanupWorker` | Calls `reconcileOrphans(false)` without `SKIP LOCKED` / advisory lock across replicas | `MediaLifecyclePostgresIT` (single-replica) |

## 2. Scale-Readiness Table (HPA Gate)

| Service | Stateless HTTP | Worker Multi-Replica Safe | HPA Status | Notes |
| --- | :---: | :---: | --- | --- |
| `gateway-service` | Yes | N/A (stateless) | **ENABLED (Default)** | Safe `1..3` replicas; shared Redis rate limits |
| `review-service` | Yes | Yes (`SKIP LOCKED`) | **READY (Opt-in)** | Requires `-WorkersVerified` in `scale.ps1` |
| `household-service` | Yes | Yes (`SKIP LOCKED`) | **READY (Opt-in)** | Requires `-WorkersVerified` |
| `booking-service` | Yes | Yes (`SKIP LOCKED` + `@Version`) | **READY (Opt-in)** | Requires `-WorkersVerified` + pool budget check |
| `commerce-service` | Yes | Yes (`SKIP LOCKED` + `PESSIMISTIC_WRITE`) | **READY (Opt-in)** | Requires `-WorkersVerified` + pool budget check |
| `provider-service` | Yes | Conditional | **GATED** | Set `SCHEDULE_STARTUP_RECOVERY_ENABLED=false` on replicas before enabling HPA |
| `notification-service` | Yes | Yes (consumer dedup + DLQ) | **READY (Opt-in)** | Verify FCM quota & dedup under multi-consumer load |
| `media-service` | Yes | **No** (`MediaCleanupWorker`) | **BLOCKED (Keep 1 replica)** | Do not scale until `MediaCleanupWorker` uses `SKIP LOCKED` or runs as dedicated single-replica CronJob |
| `postgres` / `redis` / `rabbitmq` | No | Stateful | **NEVER HPA** | Never attach generic CPU HPA to stateful data stores |
