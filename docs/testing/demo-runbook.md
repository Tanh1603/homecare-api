# HomeCare — Demo Dataset & Thesis Defense Runbook

## 1. Environment Strategy (Simplified 3-Environment Model)

HomeCare maintains **three logical environments only**:

| Environment | Purpose | Runtime / Isolation |
|---|---|---|
| **DEV** | Development, manual QA, and thesis demonstration | Existing local DEV stack (`127.0.0.1:8080`, DEV Postgres/Redis/RabbitMQ). **DEMO is a dataset provisioned into DEV, not a separate Compose stack.** |
| **TEST** | Unit tests, Testcontainers integration tests, full-stack E2E (`homecare-e2e`), and automated AI evaluation | Existing isolated `homecare-e2e` stack (`e2e/compose.e2e.yml`, ports `15432/16379/15673/25672/18080/18000/18090`, deterministic `base-seed.json`). |
| **PROD** | Future real-user deployment | Separate production credentials. Never receives synthetic accounts, demo orders, bookings, or reviews. |

## 2. Frozen Realistic Demo Dataset (`v1.0.0`)

All catalog and synthetic business data is frozen and versioned under `e2e/fixtures/demo/`:
- **`catalog-snapshot.json`:** `113` appliance models across `10` categories (`AC, AIR_PURIFIER, FAN, FRIDGE, KITCHEN_APPLIANCE, OTHER, VACUUM, WASHER, WATER_HEATER, WATER_PURIFIER`) and `25` brands — `35` `VERIFIED_PUBLIC_CATALOG` entries collected via bounded Firecrawl MCP search (`dienmayxanh.com`) with `sourceUrl` + `collectedAtUtc`, plus `78` `SYNTHETIC_DEMO` entries. Never calls Firecrawl at runtime or in CI.
- **`demo-business-seed.json`:** `16` service categories, `9` fictional Vietnamese organizations across TP.HCM / Hà Nội / Đà Nẵng, `68` synthetic `.test` identities (`1` Admin, `9` Owners, `3` Org Admins, `3` Staff, `28` Technicians, `24` Customers), `48` service offerings, `160` products (`72` appliances + `88` parts/supplies/tools), `24` households, `72` appliances.
- **`media/demo-*.png`:** `11` self-generated local PNG category illustrations uploaded & finalized via Media Service (`PUBLIC_IMAGE`, 1:1 attachment — zero external hotlinking).

Validate dataset integrity anytime:
```powershell
Set-Location homecare-api
..\homecare-ai-agent\.venv\Scripts\python.exe .\e2e\scripts\validate_demo_catalog.py
```

## 3. Safe, Idempotent Provisioning into DEV

`demo_seed.py` and `demo_journeys.py` enforce explicit target approval:
- Only local loopback hosts (`127.0.0.1`, `localhost`) are accepted; any PROD or unknown remote host is refused.
- Targeting `DEV` requires explicit `HOMECARE_DEV_SEED_APPROVED=true`.
- **Non-destructive:** never deletes or resets DEV data, never overwrites consumed inventory, and never duplicates existing orders, bookings, or completed refunds on rerun.

```powershell
Set-Location homecare-api
$env:DEMO_TARGET_ENV = "DEV"
$env:HOMECARE_DEV_SEED_APPROVED = "true"
$env:DEMO_GATEWAY_URL = "http://127.0.0.1:8080"
$env:DEMO_JWKS_URL = "http://127.0.0.1:18090"   # local JWKS or approved DEV auth endpoint
..\homecare-ai-agent\.venv\Scripts\python.exe .\e2e\scripts\demo_seed.py
..\homecare-ai-agent\.venv\Scripts\python.exe .\e2e\scripts\demo_journeys.py
```

> **Never** use `e2e.ps1 reset` against DEV. If a clean DEV reset is required before thesis defense, perform an explicit manual backup and reset of the DEV database after verifying ownership.

## 4. Repeatable Thesis Defense Walkthrough

1. **Service & Product Catalog (Mobile Customer / Web Org):** Show all 10 appliance categories, 25 brands, localized Vietnamese service offerings across HCM/HN/DN, and Media Service-hosted category thumbnails.
2. **Household Devices & Maintenance:** Show customer households (`cust_01..cust_24`) with linked appliances, active warranties, care history events, and recurring maintenance schedules.
3. **COD & After-Sales State Machine:** Walk through COD cancel-before-dispatch, COD atomic deliver + collect (`DELIVERED + PAID`), failed delivery (`RESELLABLE` stock restored vs `DAMAGED` not restored), and partial return with explicit `unitKey` → `ORG_ADMIN` rejected `403` → `ORG_OWNER` claim → Global Admin (`PERSONAL` mode) takeover + `PRIVATE_EVIDENCE` proof → `REFUNDED`.
4. **Booking & Dispatch:** Show fixed-price bookings (`booking_fixed_01..06`) with saved `serviceAddressId`, weekly technician schedules (`Mon–Sun 08:00–12:00 & 13:00–18:00`), and `PLANNED` / `ASSIGNED` allocation state.
5. **AI Assistant (Gemini API):** Show Vietnamese customer queries grounded in live Gateway read tools (devices, services, products, orders, electrical safety escalation, and read-only prompt-injection safety).

## 5. Known Boundaries & External Notes

- **Interactive Supabase Login on DEV/Mobile/Web:** Local JWKS minting is for automated TEST/seed provisioning only and is not equivalent to interactive Supabase email/password login in Mobile/Web.
- **VNPay Payment Callback:** Automated journeys verify signed VNPay Sandbox checkout URL generation (`sandbox.vnpayment.vn`, `ipnSimulated=false`) without faking IPN callbacks.
- **Gemini Model Version:** `homecare-ai-agent/.env` currently specifies `LLM_MODEL=gemini-2.5-flash` (which Google API returned `404` as unavailable for new users during live verification). Use `gemini-3.5-flash-lite` (verified live `5/6 PASS`).
