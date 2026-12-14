# HomeCare API contributor instructions

## Java imports

Apply this rule to production, unit test and integration test Java sources in all services and libraries.

- Declare imports at the top of the file after the package declaration. Use simple class names in code, including annotations, generic types and class literals.
- When two types share a name, import the enclosing type for a nested class and use `Outer.Inner` where possible.
- Preserve package-qualified strings used by configuration, reflection and external contracts. Do not edit generated sources.

## Engineering principles (SOLID, KISS, DRY, YAGNI)

### SOLID
- **Single Responsibility (S)**: Keep `Controller -> Domain Service -> Repository` and `*GrpcClientAdapter` strictly separated. Controllers only validate (`@Valid`), resolve `ActorContext`, handle `If-Match`/ETag, and return `ResponseEntity<ApiResponse<*Response>>`. Never return JPA `@Entity` from controllers or put business logic in DTOs/repositories.
- **Open/Closed (O)**: Extend behavior via cohesive enums, domain policies, and focused helper services instead of sprawling `if/else` chains across endpoints. Do not add Strategy/Factory/plugin hierarchies without at least two concrete implementations.
- **Liskov Substitution (L)**: Preserve documented error codes, nullability, ownership, and transaction semantics across implementations and test doubles. Never rely on mocks or H2 alone to prove PostgreSQL locks, constraints, or concurrency behavior.
- **Interface Segregation (I)**: Keep policy, adapter, and repository interfaces focused on what callers actually use. Do not create 1:1 `FooService`/`FooServiceImpl` interfaces solely to look abstract.
- **Dependency Inversion (D)**: Use constructor injection (`@RequiredArgsConstructor`), `@ConfigurationProperties`, and dedicated gRPC/client adapters (`libs:grpc-contracts`). Avoid field injection, static service locators, and direct cross-service database access.

### KISS
- Keep one authoritative state machine per lifecycle (e.g. `AssignmentStatus`, `BookingStatus`) with shared transition predicates instead of repeating ad-hoc status sets per endpoint.
- Keep methods small and flat; prefer Lombok `@Builder` command/parameter `record` objects over telescoping overloads or methods with `>= 5` positional arguments.
- Keep DB transactions short. **Never** hold `@Transactional` or `PESSIMISTIC_WRITE` row locks across gRPC, HTTP, or remote storage calls.

### DRY
- Centralize authorization (`*AccessPolicy`), ETag verification (`EtagSupport`), input normalization (e.g. `bookingRequestFingerprint`, canonical address formatting), error codes (`*ErrorCode`), and outbox event envelopes.
- Extract shared helpers only when multiple call sites genuinely share the same business invariant; never build premature generic frameworks.

### YAGNI
- Reuse existing HomeCare mechanisms (`AssignmentAttemptEntity`, `AssignmentCompensationRecoveryWorker`, transactional Outbox, PostgreSQL advisory locks + `lock_timeout`, bounded `AllocationPlanner`) rather than introducing distributed locks, new queues, deduplication tables, or external solver libraries without measured evidence.
- Do not refactor unrelated services or add speculative endpoints/flags outside the requested scope.

## Anti-regression guardrails (do not repeat past bugs)

- **Authorization boundaries**: Restrict technician-only actions (such as `acceptBookingOffer`) strictly to the assigned technician—never allow org dispatchers or global admins to commit an offer on a technician's behalf. Never trust client-supplied `ownerProfileId`, `requesterProfileId`, or `providerId`.
- **Fail-closed cross-service state**: Never mark `allocationStatus = "ALLOCATED"` or `assignmentStatus = "COMMITTED"` locally when the Provider gRPC client, `providerId`, or allocation response is missing or unallocated.
- **Generation & state-machine sync**: Always synchronize `assignmentGeneration` from the authoritative Provider/reserved generation—never increment independently on Booking and Provider. Keep `PLANNED` strictly internal/solver-optimizable (not acceptable/declinable by technicians); only `OFFERED` accepts/declines, and only `COMMITTED` allows field work.
- **Concurrency & durable recovery**: Never silently drop domain events (such as emergency leave) during intermediate states (`COMMITTING`, `REASSIGNING`); defer and settle them through existing recovery paths. Guard redelivered events with generation and time-window overlap checks. Re-verify technician active status and `UNAVAILABLE` exceptions in Provider before committing.
- **Compensation invariants**: If rollback after a concurrent update fails, never release Provider silently while leaving Booking `ALLOCATED`/`COMMITTED`. Transition to durable `RECONCILIATION_PENDING` / `COMPENSATION_PENDING` so `AssignmentCompensationRecoveryWorker` restores `ALLOCATED`/`COMMITTED`/`assignmentGeneration`/`assignedTechnicianId` consistency.
- **Validation, persistence & Flyway**: Match DTO `@Size`/`@NotNull` validation to Flyway column lengths (e.g. `clientRequestId <= 128`) and normalize fields consistently before idempotency fingerprinting. Never swallow outbox, audit, or financial persistence exceptions. Never edit already-applied Flyway migrations; always add a new migration.
- **Build & test discipline**: Run Gradle Wrapper (`.\gradlew.bat`) from `homecare-api/` on Windows PowerShell, never from the repo root. Run targeted unit tests and PostgreSQL `:integrationTest` for concurrency/locking/migration changes.

## Regression checks for state-changing code

Apply the checks for the paths touched by the change. Reuse existing repositories, locks, recovery workers and tests.

### Orders and payments

- Authenticate and authorize every call, including replay. Validate supplied keys. Scope order creation by buyer and key, and payment creation by buyer, order and key. Reject a changed request fingerprint under the same key. Keep unkeyed legacy requests compatible.
- Keep the database constraint and transaction as the durable guard. A retry returns the current resource with the original ID or transaction reference. A warm cache must not return a stale unpaid snapshot. Where an in-memory cache is used, never expire or evict in-flight operations.
- Test a lost response, simultaneous requests on separate connections, a cold restart, a changed payload, another buyer and a genuinely new payment attempt. Verify reservation quantity, payment references and fulfillment effects after duplicate or late VNPay callbacks.

### Delivery, refunds and warranty

- Distinguish an absent legacy quantity from an explicit zero. Reject or ignore non-positive delivery quantities before any device, linked part, warranty or care write, even if keys are present. Cover REQUIRED, OPTIONAL, NONE and linked parts.
- Legacy delivery quantities without unit keys are cumulative. Delta deliveries require stable physical unit keys. Match exact returned keys first, including previously revoked units. A replay must never consume a sibling warranty.
- Deduplicate refunds durably by order line and return ID, falling back to the event ID for legacy messages. Fail closed when both identity and unit keys are missing. Serialize refund and delivery even when no warranty exists yet. Persist unapplied refunds in the same transaction and reconcile them before delivery commits.
- Test refund before delivery, concurrent first delivery and duplicate refund, two distinct refunds, partial delivery and installation or serial registration after return. Verify coverage remains revoked and independent workmanship warranties, completed bookings and verified care history survive.
- Verify the actual Spring entry point used by controllers and listeners is transactional. Test rollback after a write through the proxied bean. An annotation on a self-invoked overload does not open a transaction.

### Booking, installation and messaging

- Persist the recovery operation before a mutating Provider RPC. Release local locks before the call. On response, retry or compensation, recheck operation ownership, generation, state and expiry. Test lost responses and stale workers. Do not discard an allocation if release is unavailable.
- Use Provider's effective interval, including buffers, for emergency leave. Test buffer-only overlap and stale generations. Keep OFFERED and COMMITTED allocations protected. A bounded solver timeout cannot prove infeasibility.
- Drive installation completion from the committed Booking event. Match the entitlement and booking before changing state. Cover replay, release to unowned ACTIVE, reassignment, cancellation and legacy rows. Never let a delayed completion reclaim a released entitlement.
- A failed claim lookup is an unknown result. Do not publish a release or mark it published. Force a real PostgreSQL transaction abort and reread the retry count, next attempt and status from a new transaction. Preserve outbox row locking and account for connection pool capacity when isolating the lookup.
- Require a correlated broker ACK and no mandatory return before marking a sent event published. Test NACK, missing binding, redelivery after a crash and retry exhaustion. Verify every required queue, binding and DLQ before switching producers. Another consumer can cause a positive ACK.
- Verify schema changes against isolated PostgreSQL with legacy rows. Assess write-lock duration, mixed-version behavior, replay of historical events and rollback before rollout. Preserve receipts and operation history during rollback.

### Existing regression suites

Start with the affected tests in `DeviceLifecycleIntegrationTest`, `HouseholdWarrantyVerificationPostgresIT`, `BookingPartsRecoveryRegressionTest`, `BookingAuthorizationAndOutboxPostgresIT`, `CommerceAndVnpayTest`, `CommerceV02MigrationAndBrokerPostgresRabbitIT` and `RelayConfirmationTest`. For query changes, measure prepared statements at multiple page sizes and preserve tenant filters, result order and lock order.
