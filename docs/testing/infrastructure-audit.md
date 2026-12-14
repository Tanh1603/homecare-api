# HomeCare — Phase 0 Full-System Infrastructure Audit

## 1. Baseline Repository Revisions (Verified 2026-12-14)
| Repository | Branch | HEAD SHA | Working Tree | Notes |
|---|---|---|---|---|
| `homecare-api` | `test/e2e-environment-isolation` | `4138f68` | Clean | Contains merged Booking Dispatch, API Stabilization & Commerce COD P1 |
| `homecare-mobile` | `develop` | `36c205c` | Clean | Contains merged Customer Polish, COD checkout & DataStore durable idempotency |
| `homecare-web` | `develop` | `0d6a074` | Clean | Contains merged Org Ops, COD dispatch/deliver & fail-closed manual refund UI |
| `homecare-ai-agent` | `dev` | `f3c9877` | Clean | Resumable run-based streaming (RabbitMQ + Redis Streams); 68 passed, 4 skipped baseline |

## 2. Component Classification Matrix
| Component | Classification | Audit Findings |
|---|---|---|
| `homecare-api/compose.infra.yml` & `compose.app.yml` | **EXTEND (isolated E2E compose)** | Uses hardcoded `container_name:`, DEV ports (`5432/6379/5672/8080`), external `homecare-shared` network. Cannot run safely side-by-side with DEV without dedicated `e2e/compose.e2e.yml`. |
| `homecare-api/docker/postgres/init-multiple-dbs.sh` | **REUSE** | Supports comma-separated `POSTGRES_MULTIPLE_DATABASES`; reused directly with `ai_agent_db` added. |
| 9 Spring Boot services + 3 libs (`common-web`, `common-persistence`, `grpc-contracts`) | **REUSE** | Health checks on `/actuator/health`, Flyway migrations, Transactional Outbox, Publisher Confirm, gRPC workload token auth, Testcontainers ITs already present. |
| `homecare-mobile/app/build.gradle.kts` | **REUSE / CONFIGURE** | Native `resolveConfig` reads `System.getenv -> .env -> Gradle property -> fallback`. Supports `API_BASE_URL` override for E2E without extra flavor dimensions. |
| `homecare-web` Next.js 16 env | **CONFIGURE** | `NEXT_PUBLIC_API_BASE_URL` is build-time; `SUPABASE_SECRET_KEY` is server-side runtime. Next.js does not auto-load `.env.e2e`; runner injects explicit env overrides. |
| `homecare-ai-agent` tools (`tools/toolsets.py`) | **EXTEND (Phase 8)** | Has `household` (devices, care history, warranties), `provider` (search, eligible), `booking` (requests, quotations, bookings, payments), `review` (eligibility, reviews). Missing `maintenance_schedules` read tool and `commerce` read tools (products, compatibility, orders/COD, returns/refunds). |
| External integrations (VNPay Sandbox IPN, Supabase Cloud, FCM) | **BLOCKED (external)** | Local environment lacks a public VNPay callback tunnel and a dedicated E2E Supabase project. Isolated E2E runs with `MEDIA_LOCAL_FALLBACK_ENABLED=true`, synthetic tokens/Testcontainers, and marks external callback suites `BLOCKED` honestly. |

## 3. Data Ownership Matrix
| Domain | Authoritative Service | Database | Cross-Service Events / Contracts |
|---|---|---|---|
| Households, Addresses, Devices, Warranties, Maintenance | `household-service` | `household_db` | Consumes `ORDER_LINE_DELIVERED`, `ORDER_REFUND_SUCCEEDED`, `INSTALLATION_COMPLETED`; serves gRPC `ResolveUserAddress`, `VerifyDevice` |
| Organizations, Technicians, Schedules, Offerings | `provider-service` | `provider_db` | Emits emergency leave / org governance events; serves gRPC offering & allocation RPCs |
| Service Requests, Quotations, Bookings, Parts Claims | `booking-service` | `booking_db` | Calls Provider/Household/Commerce gRPC; emits booking lifecycle & review/notification events |
| Products, Inventory, Orders (VNPay/COD), Returns, Manual Refunds | `commerce-service` | `commerce_db` | Outbox `ORDER_CREATED`, `ORDER_CANCELLED`, `ORDER_LINE_DELIVERED`, `ORDER_REFUND_SUCCEEDED`, `MEDIA_ATTACHED` |
| Media Uploads, Reservations, Private Evidence | `media-service` | `media_db` | Serves gRPC `ReserveMedia`, `AbortReservation`, `ResolveReservation`; supports `MEDIA_LOCAL_FALLBACK_ENABLED=true` for isolated E2E |
| Reviews & Ratings | `review-service` | `review_db` | Consumes booking/order completion events |
| Notifications | `notification-service` | `notification_db` | Consumes domain events; FCM disabled in E2E (`FCM_CREDENTIALS_JSON=""`) |
| AI Conversations, Runs, Quotas | `homecare-ai-agent` | `ai_agent_db` | Calls Gateway HTTP only; never accesses Java service databases directly |
