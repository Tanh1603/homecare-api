# HomeCare DEV / Demo Seed Dataset V2 (`seed/`)

`seed/` holds the frozen realistic catalog snapshot (`V2.3.0`), rebalanced synthetic Vietnamese business dataset, direct verified external HTTPS image URLs (no local `seed/media/` PNG bundle required), idempotent DEV provisioning/journeys/reviews scripts, and safe DEV baseline backup/restore/reset tooling.

**Environment rule (3 environments only: `DEV`, `TEST`, `PROD`):**

- **`e2e/`** is isolated **TEST** infrastructure (`homecare-e2e`, local JWKS, deterministic `base-seed.json`, disposable).
- **`seed/`** is the **DEV / demo dataset** (persistent DEV database, real approved DEV Supabase Auth users, non-destructive by default).
- **`PROD`** is strictly forbidden for synthetic accounts, demo orders, bookings, or reviews.

---

## 1. Dataset V2 Summary (Before vs After)

| Entity               |                            V1 |                V2 (`2.3.0`) | Notes                                                                                                                                                                            |
| -------------------- | ----------------------------: | ----------------------------: | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Catalog Models | 113 | 113 | 41 public catalog records, 72 synthetic records. 108 models linked to products, 5 category fallbacks. |
| Parts & Accessories (`partImages`) | 0 external | **22 groups (88/88 parts)** | `13 VERIFIED_EXACT_MODEL`, `7 VERIFIED_EXACT_PART`, `2 VERIFIED_REPRESENTATIVE` covering 100% of non-catalog-linked part products via `imageRef` |
| Product Image Coverage | 160 Storage uploads | 196 URL references | URL eligibility is checked offline. Live reachability and reuse rights require separate review. |
| Service Images (`serviceImages`) | Local PNG Storage uploads | **15/16 direct HTTPS `thumbnailUrl`** | Direct external URLs applied to both `ServiceCategory` and `ServiceOffering` (`0` Storage uploads for covered categories; `WATER_PURIFIER_SERVICE` uses fallback); existing `thumbnailMediaId` preserved untouched |
| Identities           |                            68 |                            36 | 1 Admin, 6 Org Owners, 2 Org Admins, 2 Org Staff, 12 Specialized Technicians, 14 Customers (`cust_01..cust_14`, incl. empty-state `cust_14`)                                 |
| Organizations        |                             9 |                             6 | Balanced across `BOTH` (4), `SERVICE` (1), `COMMERCE` (1) across HCM, Hà Nội, Đà Nẵng                                                                                 |
| Service Categories   |               16 (12 covered) |  **16 (16/16 covered)** | Added offerings for `AC_REPAIR_INSTALL`, `ELECTRICAL_REPAIR`, `WATER_HEATER_GAS`, `EMERGENCY_HOME_REPAIR`                                                                |
| Service Offerings    | 48 keys (**14 unique**) | **80 keys (80 unique)** | 100% unique `(orgKey, name)` validated strictly before provisioning                                                                                                            |
| Products             |  160 (all `UNKNOWN`, 0 OOS) |                 196 (diverse) | Includes 12 out-of-stock (`0`), 18 low-stock (`2`), plus `VERIFIED_COMPATIBLE`, `INCOMPATIBLE`, and `UNKNOWN` compatibility statuses                                   |
| Households / Devices |                       24 / 72 |                       18 / 68 | `cust_01` has 2 households + multiple similar ACs (AI disambiguation); 1 empty household + `cust_14` empty customer; varied purchase dates, warranties & overdue maintenance |
| Product Reviews      |                             0 |          Eligible COD reviews | Generated via `demo_journeys.py` after `DELIVERED + PAID` orders + Admin rating resync                                                                                       |

---

### Local verification only (2.3.0)

Run from the repository root using Python 3 and PostgreSQL 17 server binaries on PATH under an unprivileged user.

```powershell
python seed/scripts/validate_catalog.py
python -m unittest discover -s seed/tests -v
python seed/tests/local_postgres_smoke.py
```

The smoke test uses the existing fake gateway, converts its synthetic payloads to baseline rows for provider, commerce and household, and checks them in a temporary single-user PostgreSQL cluster. It starts no network listener, accepts no database URL and removes the cluster on exit. This covers fixture projections only. Full Flyway upgrades, Java APIs, credentials, schedules, payment and broker delivery need a separate isolated stack.

- Firecrawl references document service scope only. All prices and durations are synthetic. Positive demo inspection fees use CREDIT_FULL, zero fees use NO_FEE.
- 36 additional model references reuse existing catalog metadata. No scraped image bytes are included. Nine unrelated spare-part matches were removed.
- 15 products opt into installation with an explicit fixed-price template offered by the same merchant. The seed validates installationServiceRef locally and sends defaultInstallCategory to Commerce. This does not enforce individual offering selection at checkout.
- Fresh seeds only. Existing offerings, products and technician specialties are not overwritten by these fixture changes. Review existing rows separately. Do not reset shared environments to apply these changes.

## 2. Configuration (`seed/.env.dev`)

1. Copy `seed/.env.dev.example` to `seed/.env.dev` (git-ignored).
2. Fill in the approved DEV values:
   - `HOMECARE_DEV_SEED_APPROVED=true`
   - `DEV_APPROVED_SUPABASE_PROJECT_REF=<your-dev-ref>`
   - `DEV_SUPABASE_URL=https://<your-dev-ref>.supabase.co`
   - `DEV_SUPABASE_PUBLISHABLE_KEY=<sb_publishable_...>`
   - `DEV_SUPABASE_SECRET_KEY=<sb_secret_...>`
   - `DEV_DEMO_USER_PASSWORD=<local-dev-password>`
3. **Key compatibility:** Modern `sb_publishable_*` and `sb_secret_*` keys are sent via the `apikey` header only (never `Authorization: Bearer`). Legacy `DEV_SUPABASE_ANON_KEY` / `DEV_SUPABASE_SERVICE_ROLE_KEY` and standard `SUPABASE_URL` / `SUPABASE_PUBLISHABLE_KEY` / `SUPABASE_SECRET_KEY` / `SUPABASE_JWT_ISSUER` are supported as fallbacks (`DEV_SUPABASE_*` takes precedence).
4. **Never commit** `seed/.env.dev`, passwords, tokens, service/secret keys, or `seed/backups/`.

---

## 3. Windows PowerShell Operator Commands

Run from `homecare-api/` (if PowerShell ExecutionPolicy blocks `.ps1`, prefix with `powershell -ExecutionPolicy Bypass -File`):

### Validation, Provisioning & Live Verification

```powershell
# 1. Validate catalog provenance, external image URL rules, unique offerings, and run the seed regression tests
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 validate

# 2. Provision Dataset V2 into approved DEV (idempotent, flushed progress output)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 provision

# 3. Generate idempotent business journeys + eligible product reviews + rating resync
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 journeys

# 4. Lightweight local status (manifest + backup presence)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 status

# 5. Live API verification (actual persisted unique counts vs manifest)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 verify
```

### Baseline Backup, Restore & Safe DEV Reset (No Manual Docker Volume Deletion!)

> **Prerequisite for `restore`, `reset`, and `rebuild`:** Stop DEV application writers/workers (`api-gateway`, `*-service`, `ai-api`, `ai-worker`) while keeping `postgres` and `redis` running. All destructive commands enforce a file lock (`seed/reports/.dev-seed.lock`) and automatically create a verified SHA-256 rollback backup before mutating any database.

```powershell
# Create a verified DEV baseline backup (pg_dump + SHA-256 + seed/journey manifests + Auth UUID map)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 backup -Name baseline-v2

# List local baseline backups
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 backups

# Fast ordinary reset back to a verified baseline (preserves Supabase Auth & Storage, restores manifests)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 reset -Name baseline-v2 -ConfirmDevReset

# Equivalent restore command (backward-compatible)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 restore -Name baseline-v2 -ConfirmDevRestore

# Clean DEV reset (drops/recreates ONLY approved local DEV domain DBs; archives old manifests; auto-rollback first)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 reset -Clean -ConfirmDevReset

# Full rebuild workflow (executes clean reset + prints Flyway/provision/journeys/verify steps)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 rebuild -ConfirmDevReset -Name baseline-v2
```

### Legacy Media Audit & Safe Dry-Run Cleanup (Optional — V1 Storage Only)

> **Not required for fresh clones or direct-URL seeding.** `seed/media/` has been removed because catalog products, service categories, and service offerings now use direct external HTTPS URLs. Keep these commands only if you need to inspect or clean up legacy V1 objects left in Supabase Storage.

```powershell
# Read-only audit of active manifest media refs and backup-retained media refs
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 media-audit

# Safe dry-run cleanup preview (never deletes active, backup-retained, or unknown-owner objects)
powershell -ExecutionPolicy Bypass -File .\seed\seed.ps1 media-cleanup -DryRun
```

---

## 4. Migrating Existing DEV from V1 to V2

Because V2 fixes duplicate offering names (`14 -> 52` unique offerings) and rebalances identities (`68 -> 36`):

1. Stop DEV backend services (`compose.app.yml` / local JVM / AI worker).
2. Run `.\seed\seed.ps1 reset -Clean -ConfirmDevReset` (automatically saves a `pre-clean-reset-*` rollback backup first and preserves all existing Supabase Auth users).
3. Start DEV backend services so Flyway initializes clean schemas.
4. Run `provision` → `journeys` → `verify` → `backup -Name baseline-v2`.

---

## 5. Scope & Remote Resource Limitations

- **Local DEV DBs managed by `backup` / `restore` / `reset -Clean`:** `household_db, provider_db, booking_db, commerce_db, review_db, notification_db, media_db` (configurable via `DEV_BACKUP_DATABASES`).
- **Preserved / NOT modified by local reset:** Supabase Auth users & UUIDs, Supabase Storage objects, unrelated local databases, Docker volumes, and remote AI databases (e.g. Neon `AI_DATABASE_URL` — manage separately or use an isolated AI test DB).
- **External payment isolation:** VNPay Sandbox scenarios remain optional; if sandbox credentials/callbacks are unconfigured, core DEV seeding remains fully usable and VNPay is reported honestly without faking IPN callbacks.
