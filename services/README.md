# HomeCare Backend Services — Construction, Configuration & Run Guide

Each directory under `homecare-api/services/` is an independent Spring Boot 4.1.2 (Java 25) microservice module within the `homecare-api` multi-project Gradle build. All services share common web/security contracts via `:libs:common-web` and gRPC protobuf stubs via `:libs:grpc-contracts`.

---

## 1. Service Map & Ports

| Service | Gradle Module | HTTP Port | gRPC Port | Database (`PostgreSQL 16`) | CAP & Consistency Role | Env Example |
| :--- | :--- | :---: | :---: | :--- | :--- | :--- |
| **Discovery Service** | `:services:discovery-service` | `8761` | — | Stateless (In-Memory Registry) | Netflix Eureka Server (HTTP Basic Auth on `/eureka/**` & Dashboard) | [`services/discovery-service/.env.example`](./discovery-service/.env.example) |
| **Gateway Service** | `:services:gateway-service` | `8080` | — | Stateless + Redis `:6379` | Edge Router, Spring Cloud LoadBalancer (`lb://`), Supabase JWT Auth, Token Blacklist | [`services/gateway-service/.env.example`](./gateway-service/.env.example) |
| **Supabase Cloud (IdP)** | *External SaaS* | — | — | Supabase PostgreSQL (`auth` + `public`) | **IdP & RBAC:** Supabase Auth, `profiles`, `roles`, `permissions`, `custom_access_token_hook` | [`docs/source/supabase_init.sql`](../../docs/source/supabase_init.sql) |
| **Household Service** | `:services:household-service` | `8082` | `9082` | `household_db` | Household, Device (`@Version` ETag), Warranty, Maintenance Reminder + `household_outbox_events` | [`services/household-service/.env.example`](./household-service/.env.example) |
| **Provider Service** | `:services:provider-service` | `8083` | `9083` | `provider_db` | **CP Core:** Catalog, Technician Schedule, AI Auto-Dispatch gRPC (`@Version` + `intentId` Ledger) | [`services/provider-service/.env.example`](./provider-service/.env.example) |
| **Booking Service** | `:services:booking-service` | `8084` | `9084` | `booking_db` | **AP + Saga Orchestrator:** `booking_allocation_saga` + `booking_outbox_events` + Work Updates | [`services/booking-service/.env.example`](./booking-service/.env.example) |
| **Commerce Service** | `:services:commerce-service` | `8085` | `9085` | `commerce_db` | **CP Inventory + AP Payment:** `inventory_reservation` (15m TTL), VNPAY Sandbox `HMAC-SHA512`, `commerce_outbox_events` | [`services/commerce-service/.env.example`](./commerce-service/.env.example) |
| **Review Service** | `:services:review-service` | `8086` | — | `review_db` | Verified Service & Product Reviews (checks Booking `COMPLETED` / OrderLine `DELIVERED`) | [`services/review-service/.env.example`](./review-service/.env.example) |
| **Notification Service** | `:services:notification-service` | `8087` | — | `notification_db` | **AP Consumer:** RabbitMQ `homecare.domain.events` + `processed_events` deduplication + Inbox | [`services/notification-service/.env.example`](./notification-service/.env.example) |
| **Media Service** | `:services:media-service` | `8088` | `9088` | `media_db` | Signed Upload URLs & Media Metadata (gRPC + REST) | [`services/media-service/.env.example`](./media-service/.env.example) |

---

## 2. Environment Configuration (`.env.example` → `.env`)

1. **Root Infrastructure & Full Stack Compose (`homecare-api/.env`):**
   ```powershell
   Copy-Item homecare-api/.env.example homecare-api/.env
   ```
2. **Per-Service Runtime Env (`homecare-api/services/<service-name>/.env`):**
   `compose.app.yml` requires `services/<service-name>/.env` (`env_file` with `required: true`) on all 9 services. Copy each template and fill in your Postgres, RabbitMQ, Supabase, and internal secret values:
   ```powershell
   Copy-Item homecare-api/services/discovery-service/.env.example homecare-api/services/discovery-service/.env
   Copy-Item homecare-api/services/gateway-service/.env.example homecare-api/services/gateway-service/.env
   Copy-Item homecare-api/services/household-service/.env.example homecare-api/services/household-service/.env
   Copy-Item homecare-api/services/provider-service/.env.example homecare-api/services/provider-service/.env
   Copy-Item homecare-api/services/booking-service/.env.example homecare-api/services/booking-service/.env
   Copy-Item homecare-api/services/commerce-service/.env.example homecare-api/services/commerce-service/.env
   Copy-Item homecare-api/services/review-service/.env.example homecare-api/services/review-service/.env
   Copy-Item homecare-api/services/notification-service/.env.example homecare-api/services/notification-service/.env
   Copy-Item homecare-api/services/media-service/.env.example homecare-api/services/media-service/.env
   ```
   > **Note:** All domain services provide sensible local fallback defaults in `src/main/resources/application.properties` so you can also run them directly with `./gradlew :services:<service-name>:bootRun` once infrastructure containers are up.

---

## 3. Construction & Running Instructions

### Step 1: Start Local Infrastructure (PostgreSQL 6 DBs, Redis, RabbitMQ)
From `homecare-api/`:
```powershell
docker compose -f compose.infra.yml --env-file .env up -d
```
- **PostgreSQL 17 (`:5432`)** automatically initializes 6 databases via `docker/postgres/init-multiple-dbs.sh`: `household_db`, `provider_db`, `booking_db`, `commerce_db`, `review_db`, `notification_db`.
- **Identity Provider & RBAC**: Managed via Supabase Cloud. Run `docs/source/supabase_init.sql` in the Supabase SQL Editor to initialize schemas, RBAC tables, triggers, and seed accounts (`admin@homecare.com`, `org@homecare.com`, `technician@homecare.com`, `customer@homecare.com` with password `Homecare@2026`).
- **RabbitMQ (`:5672`, UI `:15672`)** and **Redis (`:6379`)** start with healthchecks.

### Step 2: Build Shared Libraries & Services
From `homecare-api/` (or repository root using `-p homecare-api`):
```powershell
# Compile and run unit tests across all shared libraries and microservices
.\gradlew.bat test

# Build executable Spring Boot JARs for all 9 microservices (discovery + 8 application services)
.\gradlew.bat bootJar
```

### Step 3: Run Services Locally or via Docker Compose
- **Option A — Run Application Stack via Docker Compose (after Step 1 infra is up):**
  ```powershell
  # Uses ./services/<service-name>/.env (required: true) on shared network homecare-shared
  docker compose -f compose.app.yml up --build -d
  ```
  > Do not combine `-f compose.infra.yml -f compose.app.yml` once `homecare-infra` is already running, as project-name precedence (`homecare-backend`) collides with existing `/postgres`, `/redis`, and `/rabbitmq` container names.
- **Option B — Run Individual Services via Gradle (`bootRun`):**
  > Local `application.yml` defaults keep `EUREKA_ENABLED=false` so standalone services start without Eureka (`static://` gRPC and direct `localhost` service URLs). To test discovery locally, start `:services:discovery-service:bootRun` first and run clients with `EUREKA_ENABLED=true`.
  ```powershell
  .\gradlew.bat :services:discovery-service:bootRun
  .\gradlew.bat :services:gateway-service:bootRun
  .\gradlew.bat :services:household-service:bootRun
  .\gradlew.bat :services:provider-service:bootRun
  .\gradlew.bat :services:booking-service:bootRun
  .\gradlew.bat :services:commerce-service:bootRun
  .\gradlew.bat :services:review-service:bootRun
  .\gradlew.bat :services:notification-service:bootRun
  .\gradlew.bat :services:media-service:bootRun
  ```

---

## 4. Key Architectural & Security Conventions

1. **No Cross-Service Foreign Keys (`jwt.sub` Direct Storage):**
   All user reference columns across services (`creator_user_id` / `owner_profile_id`, `requester_profile_id`, `buyer_profile_id`, `author_profile_id`, `recipient_id`, `profile_id`) store the Supabase Auth User ID / JWT Subject (`jwt.getSubject()`) directly.
2. **Unified Error Envelope (`:libs:common-web`):**
   Every service extends `BaseApiExceptionHandler`, `ServletApiResponseFactory`, and `ServletCorrelationIdFilter` from `:libs:common-web`, returning `{ status, errorCode, message, data: null, errors, meta: { timestamp, traceId } }`.
3. **Internal Workload Protection (`/internal/v1/**` & gRPC `:9082–:9088`):**
   - Blocked at `gateway-service` (`/internal/** -> denyAll()`).
   - Verified inside downstream services via `X-Internal-Workload-Token` header / gRPC metadata (`INTERNAL_WORKLOAD_TOKEN`).

---

## 5. Service Discovery & Load Balancing

1. **Registry (`discovery-service`, `:8761`):**
   - Protected with HTTP Basic auth (`EUREKA_USERNAME` / `EUREKA_PASSWORD`, role `EUREKA_ADMIN`). `/actuator/health/**` stays public for healthchecks; CSRF is ignored only on `/eureka/**`.
   - Under `prod` (`SPRING_PROFILES_ACTIVE=prod`), startup fails fast if `EUREKA_PASSWORD` is blank, shorter than `12` characters, or matches the local default (`change_me_local_eureka_password`). Production deployments must inject a strong non-default password and activate `prod`.
   - Kept internal to the Docker network (`expose: ["8761"]` in `compose.app.yml`).
2. **Gateway & gRPC Discovery Routing (Docker Compose):**
   - All 9 services load runtime config from `./services/<service-name>/.env` (`required: true` in `compose.app.yml`), enabling `EUREKA_ENABLED=true`, `lb://<service-name>` Gateway routes (leaving `AI_URL` unchanged), `discovery:///<service-name>` gRPC channels, and `EUREKA_HEALTHCHECK_ENABLED=true` on downstream servlet services (`eureka.client.healthcheck.enabled`).
   - `gateway-service` sets `spring.cloud.loadbalancer.cache.enabled: false` so it avoids double caching on top of Eureka Client's registry cache.
   - gRPC server services publish `eureka.instance.metadata-map.gRPC_port=${grpc.server.port}`, allowing `net.devh` gRPC clients (`discovery:///<service-name>`) to resolve gRPC ports natively via `DiscoveryClientNameResolver` with `GRPC_LB_POLICY=round_robin`.
3. **Scaling Boundaries:**
   - **Horizontally scalable:** Stateless services such as `review-service` (`docker compose -f compose.app.yml up -d --scale review-service=2`), where unique `eureka.instance.instance-id: ${spring.application.name}:${random.value}` prevents registry collisions.
   - **Single-replica constraint:** `booking-service` **must remain at `1` replica** (`deploy.replicas` / no `--scale booking-service=...`) because its idempotency replay guard and monotonic claim attempt tokens are currently JVM-local.
