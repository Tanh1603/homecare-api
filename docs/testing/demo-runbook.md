# HomeCare — Thesis Demo Runbook (`DEMO` Environment)

## 1. Isolation Guarantee
- The `DEMO` dataset ([demo-seed.json](../../e2e/fixtures/demo-seed.json)) is **strictly separate** from disposable `E2E` runs (`homecare-e2e`).
- `e2e/scripts/e2e.ps1 reset` **refuses** to operate on any environment where `HOMECARE_ENV != E2E` or `E2E_COMPOSE_PROJECT != homecare-e2e`, preventing accidental deletion of demo data.
- Account passwords are never committed to Git; inject them via demo environment variables (`DEMO_*_PASSWORD`).

## 2. Recommended Demo Sequence (15 Minutes)
1. **Customer Mobile (Service-First Booking):** Login as Demo Customer → browse AC Cleaning → pick slot → confirm booking.
2. **Technician Mobile:** Login as Demo Technician → accept offer → record diagnosis & quotation → complete job → verify CareRecord & workmanship warranty in Household.
3. **COD Order & Org Portal:** Customer adds warranty part to cart → selects COD → sees `CodOrderConfirmed` (no VNPay WebView) → Shop Owner dispatches COD → delivers & collects full COD atomically → verify Household warranty activated.
4. **Return & Manual Refund Governance:** Customer requests partial return for `unitKey` → Shop Owner approves (stock unchanged) → inspects & receives (`RESELLABLE`) → claims manual refund (`RF-...`) → uploads `TEST_MANUAL_REFUND_PROOF_DEMO` (`PRIVATE_EVIDENCE`) → confirms refund → verify exact `unitKey` warranty revoked while sibling remains `ACTIVE`.
5. **AI Agent Grounded Assistant:** Customer asks in Vietnamese about AC warranty, next maintenance schedule, compatible parts, COD order delivery status, and manual refund status → verify grounded answers citing verified Java evidence with zero fabricated IDs or unauthorized mutations.
