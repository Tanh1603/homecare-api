# HomeCare API

Gradle multi-project Spring Boot backend (`gateway-service` and 7 business microservices, routed over native Docker/Kubernetes Service DNS).

## Centralized Environment Profiles (Docker Compose)

Instead of maintaining 27 per-service env files, Docker Compose uses 3 centralized root templates aligned with `deploy/azure/compose.azure.yml` naming:

| Profile | Template | Real file (gitignored) | Purpose |
| --- | --- | --- | --- |
| **DEV** | `.env.dev.example` | `.env.dev` | Local Docker Compose / local infra (`compose.infra.yml`) |
| **TEST** | `.env.test.example` | `.env.test` | Isolated test stack (`*_test` DBs, Redis `/1`, RabbitMQ `/test`, stub auth) |
| **PROD** | `.env.prod.example` | `.env.prod` | Production template (`rediss://`, `amqps://`, SSL DBs, strict security flags) |

Each service in `compose.app.yml` receives **only** the environment variables it requires (least-privilege injection). Required variables fail fast (`:?`), so `TEST` can never silently fall back to `DEV` or `PROD`.

### Quick Start (Docker Compose)

```powershell
# 1. Start local infrastructure (PostgreSQL, Redis, RabbitMQ — uses inline environment defaults, no .env needed)
docker compose -f compose.infra.yml up -d

# 2. Copy the target profile template (NEVER commit .env.dev / .env.test / .env.prod)
Copy-Item .env.dev.example .env.dev

# 3. Build local JARs (Dockerfile packages prebuilt JARs) & start backend services
.\gradlew.bat bootJar --no-daemon
docker compose --env-file .env.dev -f compose.app.yml up -d --build
```

Switch to isolated `TEST` (dedicated `homecare-test-shared` network, `*_test` DBs, RabbitMQ `/test` vhost, and local `e2e-jwks` auth stub — safe side-by-side with DEV):

```powershell
docker network create homecare-test-shared
docker compose --env-file .env.test --profile test -f compose.infra.yml up -d
docker compose --env-file .env.test -f compose.app.yml up -d --build
```

Switch to `PROD`:

```powershell
docker compose --env-file .env.prod -f compose.app.yml up -d
```

### Backward Compatibility & Isolation

- **Local non-Docker runs (`./dev.sh`)**: Unchanged. Continues reading `./services/<service>/.env` when present.
- **No cross-profile leakage**: Docker Compose intentionally does **not** mount `./services/<service>/.env`, preventing local DEV credentials from leaking into `TEST` or `PROD` containers.
- **Unit & Integration Tests (Testcontainers / E2E)**: Unchanged (`.\gradlew.bat test`). Testcontainers spin up isolated ephemeral containers independently of `.env.*`.
- **Azure DEV Deployment**: Unchanged. Managed independently via `deploy/azure/` (`deploy/azure/README.md`) and Azure Key Vault.

### Validation & Regression Tests

```powershell
# Validate Compose resolution for all 3 profiles + local infra
docker compose -f compose.infra.yml config -q
docker compose --env-file .env.dev.example  -f compose.app.yml config -q
docker compose --env-file .env.test.example -f compose.app.yml config -q
docker compose --env-file .env.prod.example -f compose.app.yml config -q

# Run env profile regression suite
python tests/test_env_profiles.py -v
```

See also:
- `HELP.md` — `./dev.sh` CLI reference and fast local Docker tips.
- `docs/platform/operations.md` — Platform architecture, local observability (`compose.observability.yml`, `dev.ps1`), Kubernetes Kustomize overlays, and feature flags.
- `docs/platform/current-state.md`, `docs/platform/database-optimization.md`, `docs/platform/distributed-reliability.md`, `docs/platform/performance-methodology.md`, `docs/platform/performance-results.md`.
- `deploy/azure/README.md` — Azure DEV deployment and Key Vault secret sync.
