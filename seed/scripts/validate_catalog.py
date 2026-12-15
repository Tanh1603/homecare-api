#!/usr/bin/env python3
"""Strict schema, enum, provenance, and dedupe validator for HomeCare DEMO catalog & business seed."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

ALLOWED_DEVICE_TYPES = {
    "AC",
    "WASHER",
    "FRIDGE",
    "WATER_HEATER",
    "WATER_PURIFIER",
    "AIR_PURIFIER",
    "FAN",
    "VACUUM",
    "KITCHEN_APPLIANCE",
    "OTHER",
}
ALLOWED_PRODUCT_CATEGORIES = {
    "AC",
    "WASHER",
    "FRIDGE",
    "WATER_HEATER",
    "WATER_PURIFIER",
    "AIR_PURIFIER",
    "FAN",
    "VACUUM",
    "KITCHEN",
    "ELECTRICAL",
    "OTHER",
}
ALLOWED_PRODUCT_TYPES = {"SMALL_PART", "MAJOR_PART", "SUPPLY", "TOOL", "LARGE_APPLIANCE"}
ALLOWED_DEVICE_ELIGIBILITY = {"NONE", "OPTIONAL", "REQUIRED"}
ALLOWED_WARRANTY_TRIGGERS = {"DELIVERY_DATE", "INSTALLATION_COMPLETED", "CUSTOMER_ACTIVATION"}
ALLOWED_COMPAT_STATUSES = {"VERIFIED_COMPATIBLE", "UNKNOWN", "INCOMPATIBLE"}
ALLOWED_SERVICE_PRICE_TYPES = {"FIXED", "QUOTE_REQUIRED"}
ALLOWED_ORG_TYPES = {"SERVICE", "COMMERCE", "BOTH"}
ALLOWED_LEGAL_ENTITY_TYPES = {"COMPANY", "HOUSEHOLD_BUSINESS", "INDIVIDUAL"}
ALLOWED_ORG_ROLES = {"ORG_OWNER", "ORG_ADMIN", "ORG_STAFF", "ORG_TECHNICIAN"}
ALLOWED_MEDIA_PURPOSES = {"PUBLIC_IMAGE", "PRIVATE_EVIDENCE", "PRIVATE_DOCUMENT"}


def _load_valid_locations(api_root: Path) -> tuple[set[str], set[str]]:
    loc_path = (
        api_root
        / "services"
        / "household-service"
        / "src"
        / "main"
        / "resources"
        / "data"
        / "administrative-units"
        / "locations.json"
    )
    if not loc_path.exists():
        return set(), set()
    raw = json.loads(loc_path.read_text(encoding="utf-8"))
    provinces: set[str] = set()
    wards: set[str] = set()
    items = raw if isinstance(raw, list) else raw.get("provinces", raw.get("items", []))
    for item in items:
        if not isinstance(item, dict):
            continue
        code = str(item.get("code", "")).strip()
        level = str(item.get("level", "")).upper()
        if level == "PROVINCE" or "wards" in item:
            if code:
                provinces.add(code)
            for w in item.get("wards", []) or []:
                wcode = str(w.get("code", "")).strip()
                if wcode:
                    wards.add(wcode)
        elif level == "WARD" and code:
            wards.add(code)
    return provinces, wards


def validate_catalog_snapshot(snapshot: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    if not snapshot.get("datasetVersion"):
        errors.append("catalog-snapshot: missing datasetVersion")
    if not snapshot.get("collectedAtUtc"):
        errors.append("catalog-snapshot: missing collectedAtUtc")
    models = snapshot.get("models")
    if not isinstance(models, list) or not models:
        errors.append("catalog-snapshot: models must be a non-empty list")
        return errors

    seen_keys: set[str] = set()
    seen_brand_model: set[tuple[str, str]] = set()
    for idx, m in enumerate(models):
        prefix = f"models[{idx}]"
        key = str(m.get("key", "")).strip()
        brand = str(m.get("brand", "")).strip()
        model = str(m.get("model", "")).strip()
        name = str(m.get("name", "")).strip()
        cat = str(m.get("deviceCategory", "")).strip().upper()
        if not key or not brand or not model or not name:
            errors.append(f"{prefix}: missing mandatory key/brand/model/name")
            continue
        if key in seen_keys:
            errors.append(f"{prefix}: duplicate logical key '{key}'")
        seen_keys.add(key)
        bm = (brand.lower(), model.lower())
        if bm in seen_brand_model:
            errors.append(f"{prefix}: duplicate brand/model '{brand} {model}'")
        seen_brand_model.add(bm)
        if cat not in ALLOWED_DEVICE_TYPES:
            errors.append(f"{prefix}: invalid deviceCategory '{cat}'")
        ref_price = m.get("referencePriceVnd")
        if ref_price is not None and (not isinstance(ref_price, int) or ref_price <= 0):
            errors.append(f"{prefix}: invalid referencePriceVnd '{ref_price}'")
        warr = m.get("manufacturerWarrantyMonths")
        if warr is not None and (not isinstance(warr, int) or warr < 0 or warr > 120):
            errors.append(f"{prefix}: invalid manufacturerWarrantyMonths '{warr}'")
        prov = m.get("provenance") or {}
        fact_origin = prov.get("factOrigin")
        if fact_origin not in ("VERIFIED_PUBLIC_CATALOG", "SYNTHETIC_DEMO"):
            errors.append(f"{prefix}: invalid provenance.factOrigin '{fact_origin}'")
        elif fact_origin == "VERIFIED_PUBLIC_CATALOG":
            src_url = str(prov.get("sourceUrl") or "").strip()
            parsed = urlparse(src_url)
            if not src_url.startswith("https://") or parsed.path in ("", "/"):
                errors.append(
                    f"{prefix}: VERIFIED_PUBLIC_CATALOG must have a non-homepage https provenance.sourceUrl (got '{src_url}')"
                )
        else:
            if prov.get("sourceUrl") is not None:
                errors.append(
                    f"{prefix}: SYNTHETIC_DEMO must not set provenance.sourceUrl to a retailer/homepage URL (expected null)"
                )
        if not prov.get("collectedAtUtc"):
            errors.append(f"{prefix}: missing provenance.collectedAtUtc")
    return errors


def validate_business_seed(
    biz: dict[str, Any],
    snapshot: dict[str, Any],
    valid_provinces: set[str],
    valid_wards: set[str],
) -> list[str]:
    errors: list[str] = []
    if not biz.get("datasetVersion"):
        errors.append("demo-business-seed: missing datasetVersion")
    if biz.get("syntheticOnly") is not True:
        errors.append("demo-business-seed: syntheticOnly must be true")

    model_keys = {m["key"] for m in snapshot.get("models", []) if "key" in m}
    service_cat_codes = {c["code"] for c in biz.get("serviceCategories", []) if "code" in c}
    org_keys: set[str] = set()

    # Organizations
    for idx, org in enumerate(biz.get("organizations", [])):
        p = f"organizations[{idx}]"
        key = org.get("key", "")
        if not key or key in org_keys:
            errors.append(f"{p}: missing or duplicate org key '{key}'")
        org_keys.add(key)
        if org.get("type") not in ALLOWED_ORG_TYPES:
            errors.append(f"{p}: invalid OrganizationType '{org.get('type')}'")
        legal = org.get("legalEntityType")
        if legal not in ALLOWED_LEGAL_ENTITY_TYPES:
            errors.append(f"{p}: invalid LegalEntityType '{legal}'")
        if legal == "COMPANY":
            tc = str(org.get("taxCode", ""))
            if len(tc) != 10 or not tc.isdigit():
                errors.append(f"{p}: COMPANY requires 10-digit taxCode (got '{tc}')")
        prov_code = str(org.get("provinceCode", ""))
        ward_code = str(org.get("wardCode", ""))
        if valid_provinces and prov_code not in valid_provinces:
            errors.append(f"{p}: unknown provinceCode '{prov_code}'")
        if valid_wards and ward_code not in valid_wards:
            errors.append(f"{p}: unknown wardCode '{ward_code}'")

    # Identities
    ident_keys: set[str] = set()
    owner_count_by_org: dict[str, int] = {}
    for idx, ident in enumerate(biz.get("identities", [])):
        p = f"identities[{idx}]"
        key = ident.get("key", "")
        if not key or key in ident_keys:
            errors.append(f"{p}: missing or duplicate identity key '{key}'")
        ident_keys.add(key)
        email = str(ident.get("email", ""))
        if not email.endswith(".test"):
            errors.append(f"{p}: synthetic identity email must end with .test (got '{email}')")
        org_key = ident.get("orgKey")
        org_role = ident.get("orgRole")
        if org_key:
            if org_key not in org_keys:
                errors.append(f"{p}: unknown orgKey '{org_key}'")
            if org_role and org_role not in ALLOWED_ORG_ROLES:
                errors.append(f"{p}: invalid orgRole '{org_role}'")
            if org_role == "ORG_OWNER":
                owner_count_by_org[org_key] = owner_count_by_org.get(org_key, 0) + 1
        for skill in ident.get("skills", []) or []:
            if service_cat_codes and skill not in service_cat_codes:
                errors.append(f"{p}: unknown skill category '{skill}'")
    for ok, cnt in owner_count_by_org.items():
        if cnt != 1:
            errors.append(f"organizations[{ok}]: must have exactly 1 ORG_OWNER (found {cnt})")

    # Service Offerings
    off_keys: set[str] = set()
    for idx, off in enumerate(biz.get("serviceOfferings", [])):
        p = f"serviceOfferings[{idx}]"
        key = off.get("key", "")
        if not key or key in off_keys:
            errors.append(f"{p}: missing or duplicate offering key '{key}'")
        off_keys.add(key)
        if off.get("orgKey") not in org_keys:
            errors.append(f"{p}: unknown orgKey '{off.get('orgKey')}'")
        if service_cat_codes and off.get("category") not in service_cat_codes:
            errors.append(f"{p}: unknown service category '{off.get('category')}'")
        if off.get("priceType") not in ALLOWED_SERVICE_PRICE_TYPES:
            errors.append(f"{p}: invalid priceType '{off.get('priceType')}'")
        if not isinstance(off.get("basePrice"), int) or off["basePrice"] <= 0:
            errors.append(f"{p}: invalid basePrice '{off.get('basePrice')}'")
        if not isinstance(off.get("durationMinutes"), int) or off["durationMinutes"] <= 0:
            errors.append(f"{p}: invalid durationMinutes '{off.get('durationMinutes')}'")

    # Products
    seen_skus: set[str] = set()
    prod_keys: set[str] = set()
    for idx, prod in enumerate(biz.get("products", [])):
        p = f"products[{idx}]"
        key = prod.get("key", "")
        sku = str(prod.get("sku", "")).strip()
        if not key or key in prod_keys:
            errors.append(f"{p}: missing or duplicate product key '{key}'")
        prod_keys.add(key)
        if not sku or sku in seen_skus:
            errors.append(f"{p}: missing or duplicate SKU '{sku}'")
        seen_skus.add(sku)
        if prod.get("orgKey") not in org_keys:
            errors.append(f"{p}: unknown orgKey '{prod.get('orgKey')}'")
        if prod.get("category") not in ALLOWED_PRODUCT_CATEGORIES:
            errors.append(f"{p}: invalid product category '{prod.get('category')}'")
        if prod.get("productType") not in ALLOWED_PRODUCT_TYPES:
            errors.append(f"{p}: invalid ProductType '{prod.get('productType')}'")
        if prod.get("deviceEligibility") not in ALLOWED_DEVICE_ELIGIBILITY:
            errors.append(f"{p}: invalid DeviceEligibility '{prod.get('deviceEligibility')}'")
        if prod.get("warrantyStartTrigger") not in ALLOWED_WARRANTY_TRIGGERS:
            errors.append(f"{p}: invalid WarrantyStartTrigger '{prod.get('warrantyStartTrigger')}'")
        if not isinstance(prod.get("unitPrice"), int) or prod["unitPrice"] <= 0:
            errors.append(f"{p}: invalid unitPrice '{prod.get('unitPrice')}'")
        if not isinstance(prod.get("warrantyMonths"), int) or prod["warrantyMonths"] < 0:
            errors.append(f"{p}: invalid warrantyMonths '{prod.get('warrantyMonths')}'")
        if not isinstance(prod.get("returnWindowDays"), int) or prod["returnWindowDays"] < 0:
            errors.append(f"{p}: invalid returnWindowDays '{prod.get('returnWindowDays')}'")
        if not isinstance(prod.get("initialStock"), int) or prod["initialStock"] < 0:
            errors.append(f"{p}: invalid initialStock '{prod.get('initialStock')}'")
        mk = prod.get("catalogModelKey")
        if mk and mk not in model_keys:
            errors.append(f"{p}: unknown catalogModelKey '{mk}'")
        compat = prod.get("compatibilityStatus")
        if compat and compat not in ALLOWED_COMPAT_STATUSES:
            errors.append(f"{p}: invalid compatibilityStatus '{compat}'")
        media_purpose = prod.get("mediaPurpose")
        if media_purpose and media_purpose not in ALLOWED_MEDIA_PURPOSES:
            errors.append(f"{p}: invalid mediaPurpose '{media_purpose}'")

    # Households & Appliances
    seen_serials: set[str] = set()
    for idx, hh in enumerate(biz.get("households", [])):
        p = f"households[{idx}]"
        if hh.get("ownerKey") not in ident_keys:
            errors.append(f"{p}: unknown ownerKey '{hh.get('ownerKey')}'")
        for didx, dev in enumerate(hh.get("devices", [])):
            dp = f"{p}.devices[{didx}]"
            if dev.get("deviceType") not in ALLOWED_DEVICE_TYPES:
                errors.append(f"{dp}: invalid deviceType '{dev.get('deviceType')}'")
            sn = str(dev.get("serial", "")).strip()
            if not sn or sn in seen_serials:
                errors.append(f"{dp}: missing or duplicate serial '{sn}'")
            seen_serials.add(sn)
            mk = dev.get("catalogModelKey")
            if mk and mk not in model_keys:
                errors.append(f"{dp}: unknown catalogModelKey '{mk}'")

    return errors


def main() -> int:
    parser = argparse.ArgumentParser()
    seed_dir = Path(__file__).resolve().parent.parent
    api_root = seed_dir.parent
    parser.add_argument("--snapshot", default=str(seed_dir / "catalog" / "catalog-snapshot.json"))
    parser.add_argument("--business", default=str(seed_dir / "fixtures" / "demo-business-seed.json"))
    parser.add_argument("--snapshot-only", action="store_true")
    args = parser.parse_args()

    snap_path = Path(args.snapshot)
    if not snap_path.exists():
        print(f"ERROR: Snapshot not found at {snap_path}", file=sys.stderr)
        return 1
    snapshot = json.loads(snap_path.read_text(encoding="utf-8"))
    errors = validate_catalog_snapshot(snapshot)

    if not args.snapshot_only:
        biz_path = Path(args.business)
        if not biz_path.exists():
            errors.append(f"Business seed not found at {biz_path}")
        else:
            biz = json.loads(biz_path.read_text(encoding="utf-8"))
            provinces, wards = _load_valid_locations(api_root)
            errors.extend(validate_business_seed(biz, snapshot, provinces, wards))

    if errors:
        for err in errors:
            print(f"[INVALID] {err}", file=sys.stderr)
        print(f"VALIDATION FAILED: {len(errors)} error(s)", file=sys.stderr)
        return 1

    model_count = len(snapshot.get("models", []))
    cats = sorted({m["deviceCategory"] for m in snapshot.get("models", [])})
    brands = sorted({m["brand"] for m in snapshot.get("models", [])})
    msg = f"CATALOG VALIDATION OK: models={model_count} categories={len(cats)} ({','.join(cats)}) brands={len(brands)}"
    if not args.snapshot_only:
        biz = json.loads(Path(args.business).read_text(encoding="utf-8"))
        dev_count = sum(len(h.get("devices", [])) for h in biz.get("households", []))
        msg += (
            f" | BUSINESS SEED OK: orgs={len(biz.get('organizations', []))} "
            f"identities={len(biz.get('identities', []))} serviceCategories={len(biz.get('serviceCategories', []))} "
            f"offerings={len(biz.get('serviceOfferings', []))} products={len(biz.get('products', []))} "
            f"households={len(biz.get('households', []))} devices={dev_count}"
        )
    print(msg)
    return 0


if __name__ == "__main__":
    sys.exit(main())
