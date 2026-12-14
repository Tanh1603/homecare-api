# HomeCare DEV / Demo Seed Dataset (`seed/`)

`seed/` holds the frozen realistic catalog snapshot, synthetic Vietnamese business dataset, local category illustrations, and idempotent DEV provisioning scripts.

**Environment rule (3 environments only: `DEV`, `TEST`, `PROD`):**

- **`e2e/`** is isolated **TEST** infrastructure (`homecare-e2e`, local JWKS, deterministic `base-seed.json`, disposable).
- **`seed/`** is the **DEV / demo dataset** (persistent DEV database, real approved DEV Supabase Auth users, non-destructive).
- **`PROD`** is strictly forbidden for synthetic accounts, demo orders, bookings, or reviews.

## Directory Layout

```text
seed/
├── catalog/
│   └── catalog-snapshot.json      # 113 models (35 VERIFIED_PUBLIC_CATALOG + 78 SYNTHETIC_DEMO)
├── fixtures/
│   └── demo-business-seed.json    # 9 orgs, 68 .test users, 16 svc cats, 48 offerings, 160 products, 24 households, 72 devices
├── media/
│   └── demo-*.png                 # 11 self-generated local PNG category illustrations (zero hotlinking)
├── scripts/
│   ├── validate_catalog.py        # Strict schema, enum, dedupe, and provenance validator
│   ├── seed_dev.py                # Idempotent, crash-recoverable DEV/demo seeder
│   └── demo_journeys.py           # Idempotent business journey generator (18 journeys)
├── tests/
│   └── test_seed_scripts.py       # Unit & recovery regression tests (stdlib unittest)
├── reports/                       # Git-ignored runtime manifests (.gitkeep only)
└── README.md
```

## Catalog Provenance & Imported Attributes (Task 5)

- **35 `VERIFIED_PUBLIC_CATALOG` models:** collected once via Firecrawl MCP from public Vietnamese catalog pages (`dienmayxanh.com`), each carrying a non-homepage `https://` `provenance.sourceUrl` and `collectedAtUtc`.
- **78 `SYNTHETIC_DEMO` models:** extrapolated for balanced coverage across 10 categories and 25 brands; `provenance.sourceUrl` is strictly `null` (retailer homepage URLs are forbidden as evidence).
- **Attributes imported into existing HomeCare APIs (zero production schema changes):**
  - **Products (`POST /api/v1/products`):** `brand`, `model`, `name`, `category`, `productType`, `unitPrice` (derived from `referencePriceVnd`), `warrantyMonths` (from `manufacturerWarrantyMonths`), `returnWindowDays`, `deviceEligibility`, `warrantyStartTrigger`, `installable`, `imageMediaId`.
  - **Household Appliances (`POST /api/v1/devices`):** `name`, `deviceType` (from `deviceCategory`), `brand`, `model`, `serialNumber`, `purchaseDate`, plus child warranty, maintenance schedule (using `maintenanceCadenceMonths`), and care history.
  - **Reference-only (not stored in extra production columns):** `specs` map (`capacityHp`, `inverter`, `refrigerant`, etc.), `provenance` (`factOrigin`, `sourceUrl`, `collectedAtUtc`).

## Usage (`seed/seed.ps1` — System Python 3, Independent of AI Agent Venv)

1. Copy `seed/.env.dev.example` to `seed/.env.dev` (git-ignored) and set `DEV_APPROVED_SUPABASE_PROJECT_REF`, `DEV_SUPABASE_URL`, DEV keys, and `HOMECARE_DEV_SEED_APPROVED=true`.
2. Run commands from `homecare-api/`:

```powershell
# Validate catalog provenance + run all 14 unit/guard/backup/restore tests
.\seed\seed.ps1 validate

# Provision catalog + synthetic business data into approved DEV (real Supabase Auth)
.\seed\seed.ps1 provision

# Generate 18 idempotent business journeys
.\seed\seed.ps1 journeys

# Inspect current DEV seed/backup status or list local backups
.\seed\seed.ps1 status
.\seed\seed.ps1 backups

# Create a verified DEV baseline backup (native pg_dump + SHA-256 manifest + Auth UUID map)
.\seed\seed.ps1 backup -Name baseline-v1

# Explicitly restore an approved DEV baseline (stop DEV writers first; auto-creates rollback backup)
.\seed\seed.ps1 restore -Name baseline-v1 -ConfirmDevRestore
```

## DEV Database Topology, Safety & Verification Status

- **Backed-up local DEV databases (`compose.infra.yml`, container `postgres`):** `household_db, provider_db, booking_db, commerce_db, review_db, notification_db, media_db` (configurable via `DEV_BACKUP_DATABASES`; add `ai_agent_db` only if AI Agent uses local Postgres — remote Neon AI DB is managed separately).
- **Supabase Auth preservation:** Ordinary DEV backup/restore preserves existing Supabase Auth users and UUIDs (never deletes users or resets passwords).
- **Manifest binding & crash recovery:** Manifests bind `{environment, gatewayUrl, authMode, authIssuer, runtimeIdentity, supabaseProjectRef}`. Never replenishes sold-out products with missing manifests; unexpected Gateway errors raise immediately.
- **Verification status:** All safety guards, SHA-256 integrity checks, rollback creation, and writer-stop checks are unit-tested (`14/14 PASS`). Live end-to-end DEV `pg_dump` / `pg_restore` against a running approved DEV stack remains **`UNVERIFIED`** until executed manually on DEV.
