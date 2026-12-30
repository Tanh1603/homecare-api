#!/usr/bin/env python3
"""Strict schema, enum, provenance, and dedupe validator for HomeCare DEMO catalog & business seed."""

from __future__ import annotations

import argparse
import hashlib
import ipaddress
import json
import socket
import ssl
import sys
import urllib.request
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlparse

ALLOWED_IMAGE_USAGE_RIGHTS = {
    "ORIGINAL_PROJECT_ASSET",
    "OFFICIAL_MANUFACTURER_PUBLIC_CATALOG",
    "MANUFACTURER_PERMITTED",
    "LICENSED_STOCK",
    "UNVERIFIED_DO_NOT_REPUBLISH",
}
PERMITTED_EXTERNAL_IMAGE_RIGHTS = {
    "OFFICIAL_MANUFACTURER_PUBLIC_CATALOG",
    "MANUFACTURER_PERMITTED",
    "LICENSED_STOCK",
}
ALLOWED_IMAGE_VERIFICATION = {
    "VERIFIED_EXACT_MODEL",
    "VERIFIED_EXACT_PART",
    "VERIFIED_REPRESENTATIVE",
    "CATEGORY_ILLUSTRATION",
    "CATEGORY_FALLBACK",
    "UNAVAILABLE",
}
EXTERNAL_VERIFIED_STATUSES = {
    "VERIFIED_EXACT_MODEL",
    "VERIFIED_EXACT_PART",
    "VERIFIED_REPRESENTATIVE",
    "CATEGORY_ILLUSTRATION",
}
MAX_PRODUCT_IMAGE_URL_LEN = 255
_FORBIDDEN_SIGNED_PARAMS = {
    "x-amz-signature",
    "x-amz-credential",
    "x-amz-expires",
    "x-goog-signature",
    "signature",
    "expires",
    "sig",
    "token",
    "policy",
    "key-pair-id",
}
_FORBIDDEN_TRACKING_TOKENS = (
    "doubleclick.net",
    "googlesyndication.com",
    "googleadservices.com",
    "adservice.google.",
    "facebook.com/tr",
    "zetacx.net",
    "/pixel",
    "tracking",
)


def validate_external_image_url(url: str) -> list[str]:
    """Validate an external product image URL against HomeCare ProductInput and SSRF/rights rules."""
    errs: list[str] = []
    if not isinstance(url, str) or not url.strip():
        return ["external imageUrl must be a non-empty string"]
    if any(ch.isspace() for ch in url):
        errs.append("external imageUrl must not contain whitespace")
    if len(url) > MAX_PRODUCT_IMAGE_URL_LEN:
        errs.append(f"external imageUrl exceeds ProductInput max length {MAX_PRODUCT_IMAGE_URL_LEN} (got {len(url)})")
    parsed = urlparse(url)
    if parsed.scheme != "https" or not parsed.hostname:
        errs.append(f"external imageUrl must use https:// with a valid host (got '{url}')")
        return errs
    host = parsed.hostname.lower()
    if host in ("localhost", "localhost.localdomain") or host.endswith((".local", ".internal", ".localhost")):
        errs.append(f"external imageUrl must not target localhost or internal host '{host}'")
    try:
        ip = ipaddress.ip_address(host)
        if ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_multicast or ip.is_reserved:
            errs.append(f"external imageUrl must not target private/reserved IP '{host}'")
    except ValueError:
        pass
    lower_url = url.lower()
    for token in _FORBIDDEN_TRACKING_TOKENS:
        if token in lower_url:
            errs.append(f"external imageUrl matches forbidden tracking/ad pattern '{token}'")
            break
    qs = {k.lower() for k in parse_qs(parsed.query).keys()}
    signed_hits = sorted(qs & _FORBIDDEN_SIGNED_PARAMS)
    if signed_hits:
        errs.append(f"external imageUrl appears to be a signed/expiring URL ({', '.join(signed_hits)})")
    return errs


def is_public_resolved_host(hostname: str) -> bool:
    """Resolve DNS (IPv4 + IPv6) and reject any private, loopback, link-local, multicast, or reserved IP."""
    try:
        infos = socket.getaddrinfo(hostname, 443, type=socket.SOCK_STREAM)
    except OSError:
        return False
    if not infos:
        return False
    for info in infos:
        raw_ip = info[4][0].split("%")[0]
        ip = ipaddress.ip_address(raw_ip)
        if ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_multicast or ip.is_reserved or ip.is_unspecified:
            return False
    return True


def verify_external_image_url_live(url: str, timeout: int = 12) -> tuple[bool, str]:
    """Perform live SSRF-safe HTTPS fetch, redirect validation, and magic-byte verification."""
    static_errs = validate_external_image_url(url)
    if static_errs:
        return False, "; ".join(static_errs)
    parsed = urlparse(url)
    assert parsed.hostname
    if not is_public_resolved_host(parsed.hostname):
        return False, f"DNS resolved to non-public or unresolvable host '{parsed.hostname}'"

    class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req: Any, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> Any:
            target = urlparse(newurl)
            if target.scheme != "https" or not target.hostname or not is_public_resolved_host(target.hostname):
                raise urllib.error.URLError(f"Blocked unsafe redirect target: {newurl}")
            return super().redirect_request(req, fp, code, msg, headers, newurl)

    opener = urllib.request.build_opener(_SafeRedirectHandler, urllib.request.HTTPSHandler(context=ssl.create_default_context()))
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Mozilla/5.0 (compatible; HomeCareCatalogVerifier/2.1)",
            "Accept": "image/webp,image/png,image/jpeg,image/*;q=0.8",
        },
        method="GET",
    )
    try:
        with opener.open(req, timeout=timeout) as resp:
            final_parsed = urlparse(resp.geturl())
            if final_parsed.scheme != "https" or not final_parsed.hostname or not is_public_resolved_host(final_parsed.hostname):
                return False, f"Unsafe final URL: {resp.geturl()}"
            ctype = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            head = resp.read(32)
            if resp.status != 200 or not ctype.startswith("image/") or not _is_valid_image_bytes(head):
                return False, f"Invalid image response status={resp.status} contentType={ctype}"
            return True, f"200 {ctype}"
    except Exception as exc:
        return False, str(exc)


def _is_valid_image_bytes(data: bytes) -> bool:
    if len(data) < 16:
        return False
    # PNG, JPEG, or WebP magic headers (reject HTML/JSON disguised as images)
    return (
        data.startswith((b"\x89PNG\r\n\x1a\n", b"\xff\xd8\xff")) or data.startswith(b"RIFF") and data[8:12] == b"WEBP"
    )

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

    for field, origin in (("verifiedCount", "VERIFIED_PUBLIC_CATALOG"),
                          ("syntheticExpandedCount", "SYNTHETIC_DEMO")):
        count = sum((m.get("provenance") or {}).get("factOrigin") == origin for m in models)
        if field in snapshot and snapshot[field] != count:
            errors.append(f"{field}: expected {count} from provenance")

    seen_keys: set[str] = set()
    seen_brand_model: set[tuple[str, str]] = set()
    seen_model_image_urls: dict[str, str] = {}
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

        ext_img_url = m.get("imageUrl")
        ext_src_page = m.get("imageSourcePageUrl")
        ext_vstatus = m.get("imageVerificationStatus")
        ext_rights = m.get("imageUsageRights")
        if ext_vstatus is not None and ext_vstatus not in ALLOWED_IMAGE_VERIFICATION:
            errors.append(f"{prefix}: invalid imageVerificationStatus '{ext_vstatus}'")
        if ext_rights is not None and ext_rights not in ALLOWED_IMAGE_USAGE_RIGHTS:
            errors.append(f"{prefix}: invalid imageUsageRights '{ext_rights}'")
        if ext_img_url is not None:
            for e in validate_external_image_url(str(ext_img_url)):
                errors.append(f"{prefix}: {e}")
            src_str = str(ext_src_page or "").strip()
            src_parsed = urlparse(src_str)
            if not src_str.startswith("https://") or src_parsed.path in ("", "/"):
                errors.append(
                    f"{prefix}: imageUrl requires a non-homepage https imageSourcePageUrl (got '{src_str}')"
                )
            if ext_vstatus not in EXTERNAL_VERIFIED_STATUSES:
                errors.append(
                    f"{prefix}: external imageUrl requires imageVerificationStatus in {sorted(EXTERNAL_VERIFIED_STATUSES)} (got '{ext_vstatus}')"
                )
            if ext_rights not in PERMITTED_EXTERNAL_IMAGE_RIGHTS:
                errors.append(
                    f"{prefix}: external imageUrl requires permitted imageUsageRights (got '{ext_rights}')"
                )
            norm_img = str(ext_img_url).strip()
            if norm_img in seen_model_image_urls:
                errors.append(
                    f"{prefix}: duplicate external imageUrl '{norm_img}' already assigned to model '{seen_model_image_urls[norm_img]}'"
                )
            else:
                seen_model_image_urls[norm_img] = key
        elif ext_vstatus in EXTERNAL_VERIFIED_STATUSES:
            errors.append(f"{prefix}: imageVerificationStatus='{ext_vstatus}' requires imageUrl")

        images = m.get("images")
        if images is not None:
            if not isinstance(images, list):
                errors.append(f"{prefix}: images must be a list")
            else:
                seed_dir = Path(__file__).resolve().parent.parent
                for img_idx, img in enumerate(images):
                    ip = f"{prefix}.images[{img_idx}]"
                    if not isinstance(img, dict):
                        errors.append(f"{ip}: image entry must be an object")
                        continue
                    rights = img.get("usageRights")
                    if rights not in ALLOWED_IMAGE_USAGE_RIGHTS:
                        errors.append(f"{ip}: invalid usageRights '{rights}'")
                    vstatus = img.get("verificationStatus")
                    if vstatus not in ALLOWED_IMAGE_VERIFICATION:
                        errors.append(f"{ip}: invalid verificationStatus '{vstatus}'")
                    local_path = img.get("localPath")
                    if local_path:
                        resolved = (seed_dir / str(local_path)).resolve()
                        if not resolved.exists():
                            if not m.get("imageUrl") and vstatus != "CATEGORY_FALLBACK":
                                errors.append(f"{ip}: localPath not found '{local_path}'")
                        else:
                            raw_bytes = resolved.read_bytes()
                            if not _is_valid_image_bytes(raw_bytes):
                                errors.append(f"{ip}: localPath is not valid PNG/JPEG/WebP bytes '{local_path}'")
                            expected_sha = str(img.get("sha256") or "").strip().lower()
                            if expected_sha:
                                actual_sha = hashlib.sha256(raw_bytes).hexdigest()
                                if actual_sha != expected_sha:
                                    errors.append(f"{ip}: sha256 mismatch for '{local_path}'")

    part_images = snapshot.get("partImages")
    if part_images is not None:
        if not isinstance(part_images, dict):
            errors.append("catalog-snapshot: partImages must be an object keyed by imageRef")
        else:
            seen_part_urls: dict[str, str] = {}
            for ref, entry in part_images.items():
                rp = f"partImages[{ref}]"
                if not isinstance(entry, dict):
                    errors.append(f"{rp}: entry must be an object")
                    continue
                img_u = str(entry.get("imageUrl") or "")
                for e in validate_external_image_url(img_u):
                    errors.append(f"{rp}: {e}")
                if img_u in seen_part_urls:
                    errors.append(f"{rp}: duplicate part imageUrl '{img_u}' already used by '{seen_part_urls[img_u]}'")
                else:
                    seen_part_urls[img_u] = str(ref)
                src_str = str(entry.get("imageSourcePageUrl") or "").strip()
                src_parsed = urlparse(src_str)
                if not src_str.startswith("https://") or src_parsed.path in ("", "/"):
                    errors.append(f"{rp}: requires non-homepage https imageSourcePageUrl")
                if entry.get("imageVerificationStatus") not in EXTERNAL_VERIFIED_STATUSES:
                    errors.append(f"{rp}: requires imageVerificationStatus in {sorted(EXTERNAL_VERIFIED_STATUSES)}")
                if entry.get("imageUsageRights") not in PERMITTED_EXTERNAL_IMAGE_RIGHTS:
                    errors.append(f"{rp}: requires permitted imageUsageRights")
                if not entry.get("collectedAtUtc"):
                    errors.append(f"{rp}: missing collectedAtUtc")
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
    part_image_refs = set((snapshot.get("partImages") or {}).keys())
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
    seen_emails: set[str] = set()
    owner_count_by_org: dict[str, int] = {}
    for idx, ident in enumerate(biz.get("identities", [])):
        p = f"identities[{idx}]"
        key = ident.get("key", "")
        if not key or key in ident_keys:
            errors.append(f"{p}: missing or duplicate identity key '{key}'")
        ident_keys.add(key)
        email = str(ident.get("email", "")).strip().lower()
        if not email.endswith(".test"):
            errors.append(f"{p}: synthetic identity email must end with .test (got '{email}')")
        if email in seen_emails:
            errors.append(f"{p}: duplicate identity email '{email}'")
        seen_emails.add(email)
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
    seen_org_offering_names: dict[tuple[str, str], str] = {}
    covered_service_cats: set[str] = set()
    templates = {t["key"]: t for t in snapshot.get("serviceTemplates", [])}
    if len(templates) != len(snapshot.get("serviceTemplates", [])):
        errors.append("serviceTemplates: duplicate key")
    for ref, template in templates.items():
        for source in template.get("referenceSourceIds", []):
            if source not in snapshot.get("serviceSources", {}):
                errors.append(f"{ref}: unknown service source {source}")
    skills = {(t["orgKey"], skill) for t in biz.get("identities", [])
              if t.get("role") == "TECHNICIAN" and t.get("orgKey") for skill in t.get("skills", [])}
    offers_by_org = set()
    for idx, off in enumerate(biz.get("serviceOfferings", [])):
        p = f"serviceOfferings[{idx}]"
        key = off.get("key", "")
        if not key or key in off_keys:
            errors.append(f"{p}: missing or duplicate offering key '{key}'")
        off_keys.add(key)
        org_key = str(off.get("orgKey") or "")
        if org_key not in org_keys:
            errors.append(f"{p}: unknown orgKey '{org_key}'")
        name_norm = str(off.get("name") or "").strip().lower()
        if not name_norm:
            errors.append(f"{p}: missing offering name")
        else:
            logical_id = (org_key, name_norm)
            if logical_id in seen_org_offering_names:
                errors.append(
                    f"{p}: duplicate logical offering ({org_key}, '{off.get('name')}') "
                    f"already defined by '{seen_org_offering_names[logical_id]}'"
                )
            else:
                seen_org_offering_names[logical_id] = key
        cat_code = str(off.get("category") or "")
        if service_cat_codes and cat_code not in service_cat_codes:
            errors.append(f"{p}: unknown service category '{cat_code}'")
        elif cat_code:
            covered_service_cats.add(cat_code)
        ref = off.get("serviceRef")
        if templates:
            template = templates.get(ref)
            if not template:
                errors.append(f"{p}: missing or unknown serviceRef {ref}")
            else:
                if (org_key, ref) in offers_by_org:
                    errors.append(f"{p}: duplicate merchant/template pair")
                if (org_key, cat_code) not in skills:
                    errors.append(f"{p}: missing technician skill at this organization")
                if off.get("imageRef") != cat_code or cat_code not in snapshot.get("serviceImages", {}):
                    errors.append(f"{p}: mismatched service image")
                if off.get("partImageRef") and off["partImageRef"] not in part_image_refs:
                    errors.append(f"{p}: unknown part image")
                offers_by_org.add((org_key, ref))
                for field, source in (("category", "category"), ("priceType", "priceType"),
                                      ("basePrice", "demoBasePriceVnd"),
                                      ("durationMinutes", "demoDurationMinutes"),
                                      ("inspectionFee", "demoInspectionFeeVnd")):
                    if off.get(field) != template.get(source):
                        errors.append(f"{p}: {field} differs from {ref}")
        fee = off.get("inspectionFee", 0)
        policy = off.get("inspectionFeePolicy", "NO_FEE")
        if (not isinstance(fee, int) or fee < 0 or
                (fee == 0 and policy != "NO_FEE") or
                (fee > 0 and (off.get("priceType") != "QUOTE_REQUIRED" or
                              policy not in {"CREDIT_FULL", "NON_CREDITABLE"}))):
            errors.append(f"{p}: inconsistent inspectionFeePolicy and fee")
        if off.get("priceType") not in ALLOWED_SERVICE_PRICE_TYPES:
            errors.append(f"{p}: invalid priceType '{off.get('priceType')}'")
        if not isinstance(off.get("basePrice"), int) or off["basePrice"] <= 0:
            errors.append(f"{p}: invalid basePrice '{off.get('basePrice')}'")
        if not isinstance(off.get("durationMinutes"), int) or off["durationMinutes"] <= 0:
            errors.append(f"{p}: invalid durationMinutes '{off.get('durationMinutes')}'")
    uncovered_cats = sorted(service_cat_codes - covered_service_cats)
    if uncovered_cats:
        errors.append(
            f"serviceCategories: uncovered categories with zero offerings: {', '.join(uncovered_cats)}"
        )

    # Products
    model_categories = {m.get("key"): m.get("deviceCategory") for m in snapshot.get("models", [])}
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
        if prod.get("imageUrl") is not None:
            errors.append(f"{p}: do not duplicate raw imageUrl in demo-business-seed.json; resolve via catalogModelKey or imageRef")
        img_ref = prod.get("imageRef")
        if img_ref and img_ref not in part_image_refs:
            errors.append(f"{p}: unknown imageRef '{img_ref}' (not in catalog-snapshot partImages)")
        links = prod.get("compatibleModelKeys", [])
        if not isinstance(links, list) or not all(isinstance(link, str) for link in links):
            errors.append(f"{p}: invalid compatibleModelKeys")
            links = []
        if len(links) != len(set(links)) or (mk and links):
            errors.append(f"{p}: duplicate link or appliance used as replacement part")
        if links or prod.get("compatibilityStatus") == "VERIFIED_COMPATIBLE":
            source = urlparse(str(prod.get("compatibilitySourceUrl") or ""))
            if (not links or prod.get("compatibilityStatus") != "VERIFIED_COMPATIBLE"
                    or source.scheme != "https" or not source.hostname or source.path in ("", "/")):
                errors.append(f"{p}: exact part compatibility requires model and HTTPS source")
        if templates and not prod.get("installable") and (
                prod.get("installationServiceRef") or prod.get("defaultInstallCategory")):
            errors.append(f"{p}: installation metadata on non-installable product")
        for linked in links:
            category = model_categories.get(linked)
            if not category or ("KITCHEN" if category == "KITCHEN_APPLIANCE" else category) != prod.get("category"):
                errors.append(f"{p}: unknown or unrelated compatibleModelKeys entry {linked}")
        if templates and prod.get("installable"):
            ref = prod.get("installationServiceRef")
            template = templates.get(ref, {})
            if ((prod.get("orgKey"), ref) not in offers_by_org or
                    template.get("installationFor") != prod.get("category") or
                    template.get("category") != prod.get("defaultInstallCategory") or
                    template.get("priceType") != "FIXED"):
                errors.append(f"{p}: invalid installationServiceRef for merchant or product")
        compat = prod.get("compatibilityStatus")
        if compat and compat not in ALLOWED_COMPAT_STATUSES:
            errors.append(f"{p}: invalid compatibilityStatus '{compat}'")
        media_purpose = prod.get("mediaPurpose")
        if media_purpose and media_purpose not in ALLOWED_MEDIA_PURPOSES:
            errors.append(f"{p}: invalid mediaPurpose '{media_purpose}'")

    # Households & Appliances
    customers = {u.get("key") for u in biz.get("identities", []) if u.get("role") == "CUSTOMER"}
    household_keys, device_keys = set(), set()
    seen_serials: set[str] = set()
    for idx, hh in enumerate(biz.get("households", [])):
        p = f"households[{idx}]"
        if not hh.get("key") or hh["key"] in household_keys:
            errors.append(f"{p}: duplicate or missing household key")
        household_keys.add(hh.get("key"))
        if hh.get("ownerKey") not in customers:
            errors.append(f"{p}: unknown ownerKey '{hh.get('ownerKey')}'")
        for didx, dev in enumerate(hh.get("devices", [])):
            dp = f"{p}.devices[{didx}]"
            if not dev.get("key") or dev["key"] in device_keys:
                errors.append(f"{dp}: duplicate or missing device key")
            device_keys.add(dev.get("key"))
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
    parser.add_argument("--live-images", action="store_true", help="Also live-verify all frozen external image URLs via HTTPS + DNS + magic bytes")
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

    if args.live_images and not errors:
        urls_to_check: list[tuple[str, str]] = []
        for m in snapshot.get("models", []) or []:
            if m.get("imageUrl"):
                urls_to_check.append((f"model:{m['key']}", str(m["imageUrl"])))
        for ref, entry in (snapshot.get("partImages") or {}).items():
            if isinstance(entry, dict) and entry.get("imageUrl"):
                urls_to_check.append((f"part:{ref}", str(entry["imageUrl"])))
        for label, u in urls_to_check:
            ok, detail = verify_external_image_url_live(u)
            if not ok:
                errors.append(f"live-image[{label}]: {detail}")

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
        unique_offs = len({(o.get("orgKey"), str(o.get("name") or "").strip().lower()) for o in biz.get("serviceOfferings", [])})
        msg += (
            f" | BUSINESS SEED OK: orgs={len(biz.get('organizations', []))} "
            f"identities={len(biz.get('identities', []))} serviceCategories={len(biz.get('serviceCategories', []))} "
            f"offerings={len(biz.get('serviceOfferings', []))} (unique={unique_offs}) "
            f"products={len(biz.get('products', []))} "
            f"households={len(biz.get('households', []))} devices={dev_count}"
        )
    print(msg)
    return 0


if __name__ == "__main__":
    sys.exit(main())
