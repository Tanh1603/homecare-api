# HomeCare — DEV Demo Dataset & Provisioning Runbook

## 1. Environment Strategy (3 Logical Environments Only)

| Environment | Purpose | Runtime & Auth | Data Lifecycle |
|---|---|---|---|
| **DEV** | Development, manual QA, thesis demonstration | Local DEV Gateway (`127.0.0.1:8080`) + **real approved DEV Supabase Auth** (`supabase-dev`) | Persistent; non-destructive `seed/` dataset |
| **TEST** | Unit tests, Testcontainers integration tests, full-stack E2E (`homecare-e2e`), deterministic AI eval | Isolated `e2e/compose.e2e.yml` (`127.0.0.1:18080`) + local JWKS (`127.0.0.1:18090`) | Disposable (`e2e.ps1 reset`) |
| **PROD** | Future real-user deployment | Production credentials | Real users only; synthetic accounts/history strictly forbidden |

## 2. Separated Directory Ownership

- **`e2e/`:** Isolated **TEST** infrastructure (`compose.e2e.yml`, `.env.e2e.example`, `fixtures/base-seed.json`, `scripts/e2e.ps1`, `preflight.ps1`, `e2e_seed.py`, `e2e_scenarios.py`, `test_e2e_guards.ps1`).
- **`seed/`:** **DEV / demo dataset** (`catalog/catalog-snapshot.json`, `fixtures/demo-business-seed.json`, `media/demo-*.png`, `scripts/validate_catalog.py`, `scripts/seed_dev.py`, `scripts/demo_journeys.py`, `tests/test_seed_scripts.py`, `README.md`).

## 3. Dataset Fixture Counts (Static Files, Not Runtime Persistence)

- `seed/catalog/catalog-snapshot.json` (`v1.0.0`): `113` models (`35` `VERIFIED_PUBLIC_CATALOG` with non-homepage `dienmayxanh.com` URLs + `78` `SYNTHETIC_DEMO` with `sourceUrl: null`), `10` categories, `25` brands.
- `seed/fixtures/demo-business-seed.json`: `16` service categories, `9` synthetic organizations (HCM/HN/DN), `68` synthetic `.test` identities, `48` service offerings, `160` products, `24` households, `72` appliances.
- `seed/media/demo-*.png`: `11` self-generated local PNG category illustrations.

## 4. Provisioning into DEV (Real DEV Supabase Auth Required)

DEV **never** trusts fake TEST `/e2e/token` JWTs. `seed/scripts/seed_dev.py` enforces:
- `SEED_TARGET_ENV=DEV` + `HOMECARE_DEV_SEED_APPROVED=true`
- Loopback DEV Gateway (`:8080`, rejecting TEST `:18080` and any PROD/remote host)
- Real DEV Supabase Auth credentials (`DEV_SUPABASE_URL`, `DEV_SUPABASE_ANON_KEY`, `DEV_SUPABASE_SERVICE_ROLE_KEY`, `DEV_DEMO_USER_PASSWORD` from environment only — never logged or committed).
- If credentials are missing, exits with code `2` (`DEV SEED BLOCKED`) instead of claiming success from TEST.
- Manifests (`seed/reports/resolved-dev-seed.json`, `seed/reports/demo-journeys-manifest.json`) are bound to `{environment, gatewayUrl, authMode, authIssuer, runtimeIdentity}`; mismatched manifests are refused.

```powershell
Set-Location homecare-api
python .\seed\scripts\validate_catalog.py
python -m unittest discover -s seed/tests -v

$env:SEED_TARGET_ENV = "DEV"
$env:HOMECARE_DEV_SEED_APPROVED = "true"
$env:SEED_GATEWAY_URL = "http://127.0.0.1:8080"
$env:DEV_SUPABASE_URL = "https://<approved-dev-project>.supabase.co"
$env:DEV_SUPABASE_ANON_KEY = "<dev-anon-key>"
$env:DEV_SUPABASE_SERVICE_ROLE_KEY = "<dev-service-role-key>"
$env:DEV_DEMO_USER_PASSWORD = "<dev-demo-password>"

python .\seed\scripts\seed_dev.py
python .\seed\scripts\demo_journeys.py
```

## 5. Current DEV Persistence & Auth Status

- **Actual DEV persisted entities & interactive DEV Supabase Auth provisioning:** **`BLOCKED`** in this automated PR #34 run (requires explicit DEV Supabase service-role credentials and running DEV stack; intentionally NOT claimed as verified using TEST `/e2e/token`).
- **Never** run `e2e.ps1 reset` against DEV. Any pre-defense DEV reset must be an explicit manual operation with prior backup.
