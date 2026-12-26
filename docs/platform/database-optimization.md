# PostgreSQL Optimization & Connection Budget

## 1. Connection Pool Budget Calculation

Each microservice owns an independent PostgreSQL database (7 databases total). To stay safely inside PostgreSQL `max_connections` (default `100` on local Postgres 17 / `100` on Neon free/launch tier, minus `3` superuser reserved = **97 usable connections**), HikariCP pools are bounded per service:

| Service | Database | Pool Max (1 replica) | Pool Max (HPA max=3) | Surge (+1 rolling pod) |
| --- | --- | ---: | ---: | ---: |
| `household-service` | `household_db` | 3 (local/Azure) / 5 (DEV) | 9 | +3 |
| `provider-service` | `provider_db` | 3 (local/Azure) / 5 (DEV) | 9 | +3 |
| `booking-service` | `booking_db` | 5 | 15 | +5 |
| `commerce-service` | `commerce_db` | 5 | 15 | +5 |
| `review-service` | `review_db` | 2 (Azure/K8s) / 3 (DEV) | 6 | +2 |
| `notification-service` | `notification_db` | 2 (Azure/K8s) / 3 (DEV) | 6 | +2 |
| `media-service` | `media_db` | 2 (Azure/K8s) / 3 (DEV) | 6 | +2 |
| **Java Backend Total** | **7 DBs** | **22** (Azure/K8s) / **29** (DEV) | **66** | **+22 (88 peak)** |
| `homecare-ai-agent` (external) | `ai_agent_db` | 5 | 5 | +2 |
| Migrations / Admin / Exporter | — | 4 | 4 | — |
| **Grand Total** | — | **31** | **75** | **97 (within limit)** |

Key HikariCP settings applied across `compose.app.yml`, `deploy/azure/compose.azure.yml`, and `deploy/kubernetes/local.yaml.in`:
- `SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=0` (scales down idle connections on Neon/local).
- `SPRING_DATASOURCE_HIKARI_IDLE_TIMEOUT=60000` (60s).
- `SPRING_DATASOURCE_HIKARI_MAX_LIFETIME=300000` (5m, below Neon idle compute suspension).

## 2. Candidate Index & Query Plan Verification

Existing audit tooling in `deploy/kubernetes/db-audit.ps1` and `deploy/kubernetes/booking-plan.sql` inspects:
- `pg_stat_activity` active vs `max_connections`.
- `pg_stat_user_tables` (`seq_scan`, `idx_scan`, `n_dead_tup`) across all 7 databases.
- Rollback-safe `EXPLAIN (ANALYZE, BUFFERS, SETTINGS)` for open-booking lookups (`requester_profile_id`, `assigned_technician_profile_id`, `status IN ('REQUESTED', 'ASSIGNED')`) comparing before/after candidate composite indexes (`bookings(requester_profile_id, status)` and `bookings(assigned_technician_profile_id, status)`).

**Decision (No speculative migration added):** Per KISS/YAGNI, candidate indexes are NOT added to Flyway migrations until representative dataset benchmarks (`>10k` rows) show sequential scan cost exceeding index scan cost.

## 3. Measurement Status

| Check | Command | Status |
| --- | --- | --- |
| Connection pool budget math | Audited from `compose.app.yml`, `compose.azure.yml`, `render.py` | `VERIFIED` |
| Live `EXPLAIN (ANALYZE, BUFFERS)` before/after on k3d | `.\deploy\kubernetes\db-audit.ps1 -CompareBookingPlan` | `PENDING` (requires running k3d lab with seeded dataset) |
| `pg_stat_statements` slow query report | Requires `shared_preload_libraries=pg_stat_statements` on local cluster | `PENDING` |
