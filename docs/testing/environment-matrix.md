# HomeCare — Cross-Repository Environment Matrix & Configuration Precedence

## 1. Logical Environments
| Environment | Compose Project / Host | Postgres | Redis | RabbitMQ | Gateway | Web | AI Agent | Commerce COD & Claim Flags |
|---|---|---|---|---|---|---|---|---|
| **TEST** | Testcontainers / H2 / SQLite | Ephemeral per test | Ephemeral / mock | Ephemeral Testcontainers | In-process | Vitest JSDOM | SQLite / fakeredis | Per-test override |
| **E2E** | `homecare-e2e` (`e2e/compose.e2e.yml`) | `localhost:15432` (8 DBs incl. `ai_agent_db`) | `localhost:16379` | `localhost:15673` | `http://localhost:18080` | `http://localhost:13000` | `http://localhost:18000` | `true` / `true` (E2E only) |
| **DEV** | `homecare-infra` + `homecare-backend` | `localhost:5432` | `localhost:6379` | `localhost:5672` | `http://localhost:8080` | `http://localhost:3000` | `http://localhost:8000` | `false` / `false` (default) |
| **DEMO** | Dedicated isolated DB/project | Dedicated demo DB | Dedicated DB index | Dedicated vhost | Dedicated port/URL | Dedicated URL | Dedicated `ai_agent_db` | Opt-in for thesis demo |
| **STAGING** | Staging cluster | Staging RDS/PG | Staging Redis | Staging RabbitMQ | Staging Gateway + public VNPay callback | Staging Web | Staging AI | Controlled rollout |
| **PROD** | Production cluster | Prod PG | Prod Redis | Prod RabbitMQ | Prod Gateway | Prod Web | Prod AI | **`false` / `false` default** in `application.yml` |

## 2. Configuration Precedence per Repository
1. **`homecare-api` (Spring Boot):**
   - Precedence: Process environment variables → `compose.e2e.yml` / `.env.e2e` → `services/<svc>/src/main/resources/application.yml`.
   - Production defaults (`COMMERCE_COD_ENABLED:false`, `COMMERCE_MANUAL_REFUND_CLAIM_ENABLED:false`) MUST remain `false` in `application.yml`.
2. **`homecare-web` (Next.js 16):**
   - Precedence: Runner-injected process env → `.env.local` → `.env`. (Next.js does NOT auto-load `.env.e2e`.)
   - **Build-time:** `NEXT_PUBLIC_API_BASE_URL`, `NEXT_PUBLIC_SUPABASE_URL`, `NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY`, `NEXT_PUBLIC_USE_MOCK_API`.
   - **Server runtime:** `SUPABASE_SECRET_KEY`.
   - For E2E: run with `NEXT_PUBLIC_API_BASE_URL=http://localhost:18080/api/v1` and `PORT=13000`.
3. **`homecare-mobile` (Android Gradle `app/build.gradle.kts`):**
   - Precedence: `System.getenv(key)` → `rootProject/.env` → Gradle `-Pkey=...` → fallback default.
   - For E2E emulator build: pass `API_BASE_URL=http://10.0.2.2:18080/api/v1/` and `WEB_BASE_URL=http://10.0.2.2:13000` via environment variables; clear emulator app data (`adb shell pm clear com.tanh.homecare_mobile.customer`) before switching environments so DataStore/session state never leaks across DEV and E2E.
   - Never embed server-side secrets in APKs.
4. **`homecare-ai-agent` (Pydantic Settings):**
   - Precedence: Process environment variables → `.env` → `src/homecare_ai/config.py` defaults.
   - For E2E: `APP_ENV=test`, dedicated `AI_DATABASE_URL` (`ai_agent_db`), `AI_GATEWAY_URL=http://gateway:8080`, `LLM_ALLOW_REMOTE=false` for deterministic runs; real-model evaluation is opt-in and budget-capped via `AGENT_TOTAL_TOKEN_LIMIT`.

## 3. Secret Handling & Safety Rules
- Only `.env*.example` templates are committed. Real `.env`, `.env.local`, and `.env.e2e` are gitignored.
- `e2e/scripts/preflight.ps1` validates resolved targets (`HOMECARE_ENV=E2E`, `E2E_COMPOSE_PROJECT=homecare-e2e`, non-DEV ports, sandbox VNPay URL) and fails closed before any start, seed, test run, or cleanup.
- Preflight and runner scripts never print passwords, JWTs, merchant secrets, or internal workload tokens.
