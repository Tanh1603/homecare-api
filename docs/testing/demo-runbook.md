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

- Catalog 2.3.0 includes 113 models (41 public catalog labels, 72 synthetic), 10 device categories and 25 brands.
- Business fixture 2.3.0 includes 16 service categories, 6 organizations, 36 test identities, 80 offerings, 197 products, 18 households and 68 devices.
- For an isolated database check, follow [local verification](../../seed/README.md#local-verification-only-230). Stop there for a local-only audit.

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

## 5. DEV Baseline Backup & Explicit Safe Restore (`seed/seed.ps1`)

Copy `seed/.env.dev.example` to `seed/.env.dev` (git-ignored) and use `seed/seed.ps1` (uses system Python 3, independent of `homecare-ai-agent/.venv`):

```powershell
.\seed\seed.ps1 validate
.\seed\seed.ps1 provision
.\seed\seed.ps1 journeys
.\seed\seed.ps1 backup -Name baseline-v1
.\seed\seed.ps1 backups

# Stop DEV application writers/workers before restore, then:
.\seed\seed.ps1 restore -Name baseline-v1 -ConfirmDevRestore
```

- **Included local DEV databases (`compose.infra.yml`):** `household_db`, `provider_db`, `booking_db`, `commerce_db`, `review_db`, `notification_db`, `media_db` (add `ai_agent_db` in `DEV_BACKUP_DATABASES` only if AI Agent uses local Postgres; remote Neon AI DB is separate).
- **Safety:** Verifies exact `DEV_APPROVED_SUPABASE_PROJECT_REF`, manifest `targetBinding`, SHA-256 dump checksums, stopped DEV writers, creates automatic `pre-restore-<timestamp>` rollback backup, restores via `pg_restore`, flushes only DEV Redis, and preserves Supabase Auth users/UUIDs. Never runs automatically at startup and never touches TEST (`homecare-e2e`).

## 6. Current DEV Persistence & Restore Status

- **Actual DEV persisted entities & interactive DEV Supabase Auth provisioning:** **`BLOCKED`** until executed against the approved DEV Supabase project.
- **Live DEV `pg_dump` / `pg_restore` execution:** **`UNVERIFIED`** against a running DEV stack (all safety guards, checksum verification, rollback creation, and writer-stop checks are unit-tested: `14/14 PASS`).
- **Never** run `e2e.ps1 reset` against DEV.

### Rehearsal checks for isolated TEST

- Compare the same service template across providers. Offers off_58 through off_80 reuse catalog terms with another organization whose technician has the matching skill. They are synthetic quotes. Confirm actual coverage, credentials and availability via Gateway before booking.
- Use cust_13 for J01. After running demo_journeys.py on TEST, inspect journeys.booking_no_device.bookingId and retrieve the same booking as the customer. Check deviceId is absent or null. Repeat with the saved manifest and expect REUSED_EXISTING with the same ID. A missing entry means J01 did not run.
- Use cust_01 for the linked-device comparison (booking_fixed_01). Verify both records on Web and Android with their respective accounts. Record screenshots separately, since the seed cannot verify client synchronization.
- After provisioning on isolated TEST, run `.\seed\seed.ps1 verify`. Expect `counts.verifiedInstallationLinks` to equal 15 for this fixture. Each merchant must expose the expected offering ID through GET /api/v1/services/affiliated. Older manifests missing the link need a fresh provision on TEST. This read-only check does not test checkout, available time slots or payment.

### Release checks for the demo dataset

- Confirm that the auth issuer contains the demo users and that the JWT subject of each owner matches the existing organization membership. A Neon branch copies database rows independently of Supabase Auth. Recreating an email does not preserve its subject.
- Check the live product detail against the intended merchant and installation category. Confirm the exact offering is FIXED and returned by that merchant's affiliation endpoint. Old inventory is preserved. Mismatches fail verification and need explicit migration.
- Inspect includedWork and excludedWork on fixed and quote-based services. The demo text describes synthetic packages. Provisioning fills blank scope fields and preserves custom text.
- For DEMO-PRT-089, compare [AC0820/10 accessories](https://www.home-appliances.philips/nl/nl/p/AC0820_10) with [FY0194/30 specifications](https://www.home-appliances.philips/gb/en/p/FY0194_30). Price and stock are synthetic. The catalog link alone does not populate commerce part_compatibilities.

### Journey coverage and personas

[Demo matrix](../../seed/fixtures/demo-journeys.csv) assigns J01–J20 to 14 customer identities. Coverage describes how to prepare a scenario, never a test verdict. API entries have a journey producer. TEST_ONLY requires the isolated target. PARTIAL requires extra evidence (rescheduling for J08, sandbox IPN for J10). MANUAL entries need independent execution. Retain the same dispute for J14 and J15. Keep cust_14 empty until the two-client sync check. Use fresh bookings for mutually exclusive outcomes.

Only link an AC from the same customer on air-conditioning journeys. Customers without one may book without a linked device. Existing booking IDs are reused, so inspect historical device links separately. The revised quotation attached to a booking is distinct from the initial service request in J03.

An appliance's catalogModelKey establishes model identity only. Count compatibleModelKeys on sourced parts separately. Missing evidence means UNKNOWN. For svc-18 and svc-19 the image illustrates the consumable, not the technician. External image availability and usage rights require separate verification.
