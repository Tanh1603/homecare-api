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

## Usage

### 1. Validate catalog & run Python seed tests
```powershell
python .\seed\scripts\validate_catalog.py
python -m unittest discover -s seed/tests -v
```

### 2. Provision into DEV (requires real DEV Supabase Auth + explicit approval)
DEV never trusts fake TEST `/e2e/token` JWTs. If DEV Supabase credentials are missing, `seed_dev.py` exits with code `2` (`DEV SEED BLOCKED`).

```powershell
$env:SEED_TARGET_ENV = "DEV"
$env:HOMECARE_DEV_SEED_APPROVED = "true"
$env:SEED_GATEWAY_URL = "http://127.0.0.1:8080"
$env:DEV_SUPABASE_URL = "https://<approved-dev-project>.supabase.co"
$env:DEV_SUPABASE_ANON_KEY = "<dev-anon-key>"
$env:DEV_SUPABASE_SERVICE_ROLE_KEY = "<dev-service-role-key>"
$env:DEV_DEMO_USER_PASSWORD = "<local-dev-demo-password>"

python .\seed\scripts\seed_dev.py
python .\seed\scripts\demo_journeys.py
```

### 3. Safety & Recovery Guarantees
- **Manifest binding:** `resolved-dev-seed.json` and `demo-journeys-manifest.json` store `targetBinding` (`environment`, `gatewayUrl`, `authMode`, `authIssuer`, `runtimeIdentity`); mismatched manifests are refused.
- **Crash recovery:** Re-running `seed_dev.py` resumes unpublished/inactive offerings, uninitialized product inventory (without ever replenishing consumed stock), and missing device warranties/schedules/care history.
- **No broad error swallowing:** Unexpected Gateway errors raise immediately.
