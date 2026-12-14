#!/usr/bin/env python3
"""Idempotent DEMO dataset provisioner for an explicitly approved DEV (or TEST) Gateway.

DEMO is a dataset, NOT a separate Compose environment. Reuses E2EClient from e2e_seed.py.
Guarantees:
- Explicit target validation: allows only approved loopback DEV/TEST Gateways; refuses PROD/unknown hosts.
- Non-destructive: NEVER deletes or resets existing DEV data.
- Zero duplicates on repeated runs across orgs, members, techs, offerings, products, households, devices.
- Uploads & finalizes clean local PNG category illustrations via Media Service (no external hotlinking).
- NEVER overwrites/replenishes inventory on already-existing products so business journey consumption is preserved.
"""

from __future__ import annotations

import json
import os
import sys
import urllib.request
import uuid
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any

from urllib.parse import urlparse

from e2e_seed import E2EClient, GatewayHttpError, _items

DEMO_NAMESPACE = uuid.UUID("c19a7e40-8b2d-4f6a-9d1e-5a3c7b9f2e40")
APPROVED_LOOPBACK_HOSTS = {"127.0.0.1", "localhost"}


def validate_approved_demo_target(gateway_url: str, auth_url: str, target_env: str) -> None:
    """Enforce explicit DEV/TEST target approval and block PROD or unapproved remote hosts."""
    env_upper = (target_env or "").strip().upper()
    if env_upper not in {"DEV", "TEST"}:
        raise RuntimeError(f"Refused: DEMO_TARGET_ENV must be DEV or TEST (got '{target_env}'). PROD is forbidden.")
    gw_parsed = urlparse(gateway_url)
    auth_parsed = urlparse(auth_url)
    for label, parsed in (("Gateway", gw_parsed), ("Auth/JWKS", auth_parsed)):
        host = (parsed.hostname or "").lower()
        if "prod" in host or "production" in host:
            raise RuntimeError(f"Refused: {label} host '{host}' looks like PROD.")
        if host not in APPROVED_LOOPBACK_HOSTS:
            raise RuntimeError(
                f"Refused: {label} host '{host}' is not an approved local loopback target ({sorted(APPROVED_LOOPBACK_HOSTS)})."
            )
    if env_upper == "DEV" and os.environ.get("HOMECARE_DEV_SEED_APPROVED", "").lower() != "true":
        raise RuntimeError(
            "Refused: Targeting DEV requires explicit HOMECARE_DEV_SEED_APPROVED=true. "
            "DEV seed is non-destructive and never auto-deletes existing DEV data."
        )


class DemoClient(E2EClient):
    """Same Gateway/JWKS client using a distinct deterministic UUIDv5 namespace for DEMO."""

    def mint_token(self, identity: dict[str, Any]) -> tuple[str, str]:
        key = identity["key"]
        sub = str(uuid.uuid5(DEMO_NAMESPACE, f"homecare-demo:{key}"))
        if key in self._tokens:
            return sub, self._tokens[key]
        role = identity["role"]
        roles = [role]
        if role == "ORGANIZATION":
            roles.append("PROVIDER")
        payload = {
            "sub": sub,
            "email": identity["email"],
            "roles": roles,
            "user_status": identity.get("status", "ACTIVE"),
            "full_name": identity.get("fullName", f"Demo {key}"),
        }
        req = urllib.request.Request(
            f"{self.jwks_url}/e2e/token",
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        token = data["access_token"]
        self._tokens[key] = token
        return sub, token

    def upload_public_image(self, token: str, org_id: str, png_path: Path) -> str:
        png_bytes = png_path.read_bytes()
        init_up = self.request(
            "POST",
            "/api/v1/media/uploads/init",
            token,
            org_id=org_id,
            body={
                "purpose": "PUBLIC_IMAGE",
                "fileName": png_path.name,
                "contentType": "image/png",
                "expectedSizeBytes": len(png_bytes),
                "organizationId": org_id,
            },
        )["data"]
        media_id = init_up["mediaId"]
        upload_url = init_up["uploadUrl"]
        if upload_url.startswith("/"):
            upload_url = f"{self.gateway_url}{upload_url}"
        put_req = urllib.request.Request(
            upload_url,
            data=png_bytes,
            headers={"Content-Type": "image/png", "Authorization": f"Bearer {token}"},
            method="PUT",
        )
        with urllib.request.urlopen(put_req, timeout=15) as resp:
            if not (200 <= resp.status < 300):
                raise RuntimeError(f"Media PUT failed: HTTP {resp.status}")
        self.request(
            "POST",
            f"/api/v1/media/uploads/{media_id}/confirm",
            token,
            org_id=org_id,
            body={},
        )
        return str(media_id)


def provision_demo(
    biz_seed_path: Path,
    media_dir: Path,
    gateway_url: str,
    jwks_url: str,
    existing_manifest: dict[str, Any] | None = None,
) -> dict[str, Any]:
    biz = json.loads(biz_seed_path.read_text(encoding="utf-8"))
    client = DemoClient(gateway_url, jwks_url)
    prev_media = (existing_manifest or {}).get("uploadedMedia", {})

    # 1. Mint deterministic identities
    identities: dict[str, dict[str, Any]] = {}
    tokens: dict[str, str] = {}
    for ident in biz["identities"]:
        sub, tok = client.mint_token(ident)
        identities[ident["key"]] = {**ident, "sub": sub}
        tokens[ident["key"]] = tok
    admin_tok = tokens["demoAdmin"]

    # 2. Provision expanded Service Categories (idempotent by code)
    existing_cats = {
        c["code"]: c for c in _items(client.request("GET", "/api/v1/service-categories", admin_tok))
    }
    service_categories: dict[str, str] = {}
    for idx, cat in enumerate(biz["serviceCategories"]):
        code = cat["code"]
        if code in existing_cats:
            service_categories[code] = existing_cats[code]["id"]
            continue
        created = client.request(
            "POST",
            "/api/v1/admin/service-categories",
            admin_tok,
            body={
                "code": code,
                "name": cat["name"],
                "description": f"Danh mục dịch vụ {cat['name']} (HomeCare Demo)",
                "iconName": "wrench",
                "displayOrder": 10 + idx,
                "active": True,
                "requiresQualification": bool(cat.get("requiresQualification", False)),
                "riskLevel": cat.get("riskLevel", "LOW"),
                "minWorkmanshipDays": 0,
                "maxWorkmanshipDays": 90,
                "defaultWorkmanshipDays": cat.get("defaultWorkmanshipDays", 14),
            },
        )["data"]
        service_categories[code] = created["id"]

    # 3. Provision 9 Organizations + Admin approval
    orgs: dict[str, dict[str, Any]] = {}
    for org_cfg in biz["organizations"]:
        ok = org_cfg["key"]
        owner_tok = tokens[f"owner_{ok}"]
        existing_orgs = _items(client.request("GET", "/api/v1/organizations/my", owner_tok))
        matched = next(
            (o for o in existing_orgs if (o.get("organizationName") or o.get("name")) == org_cfg["name"]),
            None,
        )
        if matched is None:
            matched = client.request(
                "POST",
                "/api/v1/organizations",
                owner_tok,
                body={
                    "name": org_cfg["name"],
                    "type": org_cfg["type"],
                    "legalEntityType": org_cfg["legalEntityType"],
                    "taxCode": org_cfg["taxCode"],
                    "phone": org_cfg["phone"],
                    "city": org_cfg["city"],
                    "address": f"Văn phòng {org_cfg['name']}, {org_cfg['city']}",
                    "description": f"Đơn vị dịch vụ & vật tư giả lập HomeCare ({org_cfg['specialty']}).",
                    "identityEvidenceRefs": f"demo/evidence/{ok}-license.pdf",
                },
            )["data"]
        org_id = matched.get("organizationId") or matched["id"]
        org_status = matched.get("organizationStatus") or matched.get("status")
        if org_status not in ("APPROVED", "ACTIVE"):
            matched = client.request(
                "POST",
                f"/api/v1/admin/organizations/{org_id}/approve",
                admin_tok,
                body={"note": "DEMO dataset approval"},
            )["data"]
            org_status = matched.get("organizationStatus") or matched.get("status")
        orgs[ok] = {
            "id": org_id,
            "name": matched.get("organizationName") or matched.get("name"),
            "status": org_status,
            "type": matched["type"],
            "provinceCode": org_cfg["provinceCode"],
            "wardCode": org_cfg["wardCode"],
        }

    # 4. Provision Memberships (ORG_ADMIN, ORG_STAFF, ORG_TECHNICIAN)
    members_cache: dict[str, set[str]] = {}
    for ok, org in orgs.items():
        cur = _items(
            client.request(
                "GET",
                "/api/v1/organizations/current/members?page=1&size=100",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            )
        )
        members_cache[ok] = {m["userId"] for m in cur if m.get("userId")}

    for ident in biz["identities"]:
        ok = ident.get("orgKey")
        role = ident.get("orgRole")
        if not ok or role == "ORG_OWNER":
            continue
        sub = identities[ident["key"]]["sub"]
        if sub in members_cache[ok]:
            continue
        try:
            client.request(
                "POST",
                "/api/v1/organizations/current/members",
                tokens[f"owner_{ok}"],
                org_id=orgs[ok]["id"],
                body={"userId": sub, "role": role},
            )
            members_cache[ok].add(sub)
        except GatewayHttpError as exc:
            if not (exc.status == 409 and "MEMBER_ALREADY_EXISTS" in exc.body):
                raise

    # 5. Provision Technicians + Real Weekly Schedules (08:00-12:00 & 13:00-18:00 Mon-Sun)
    technicians: dict[str, dict[str, Any]] = {}
    days_of_week = ["MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"]
    weekly_intervals = []
    for dow in days_of_week:
        weekly_intervals.append({"dayOfWeek": dow, "startTime": "08:00:00", "endTime": "12:00:00"})
        weekly_intervals.append({"dayOfWeek": dow, "startTime": "13:00:00", "endTime": "18:00:00"})
    schedule_payload = {
        "timezone": "Asia/Ho_Chi_Minh",
        "effectiveFrom": date.today().isoformat(),
        "intervals": weekly_intervals,
    }
    tech_by_org: dict[str, list[dict[str, Any]]] = {}
    for ok, org in orgs.items():
        if org["type"] == "COMMERCE":
            continue
        tech_by_org[ok] = _items(
            client.request(
                "GET",
                f"/api/v1/technicians?providerId={org['id']}&includeInactive=true&page=1&size=100",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            )
        )

    for ident in biz["identities"]:
        if ident["role"] != "TECHNICIAN":
            continue
        ok = ident["orgKey"]
        org = orgs[ok]
        if org["type"] == "COMMERCE":
            continue
        sub = identities[ident["key"]]["sub"]
        matched = next(
            (t for t in tech_by_org[ok] if t.get("profileId") == sub or t.get("fullName") == ident["fullName"]),
            None,
        )
        if matched is None:
            matched = client.request(
                "POST",
                "/api/v1/technicians",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
                body={
                    "providerId": org["id"],
                    "profileId": sub,
                    "fullName": ident["fullName"],
                    "specialties": ident.get("skills", ["AC_CLEANING_MAINTENANCE"]),
                    "experienceYears": 4,
                    "status": "ACTIVE",
                    "serviceAreaCodes": [org["provinceCode"], org["wardCode"]],
                },
            )["data"]
            tech_by_org[ok].append(matched)
        # Ensure technician has a real active weekly schedule (idempotent check)
        sched_overview = client.request(
            "GET",
            f"/api/v1/technicians/{matched['id']}/weekly-schedules",
            tokens[f"owner_{ok}"],
            org_id=org["id"],
        ).get("data") or {}
        if not sched_overview.get("currentRule"):
            client.request(
                "PUT",
                f"/api/v1/technicians/{matched['id']}/weekly-schedules",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
                body=schedule_payload,
            )
        technicians[ident["key"]] = {
            "id": matched["id"],
            "profileId": sub,
            "organizationId": org["id"],
        }

    # 6. Upload & finalize clean local category PNGs via Media Service (1:1 per newly created offering/product)
    uploaded_media: dict[str, str] = dict(prev_media)

    def upload_media_for_entity(entity_key: str, org_key: str, category: str) -> str | None:
        if entity_key in uploaded_media:
            return uploaded_media[entity_key]
        png = media_dir / f"demo-{category.lower()}.png"
        if not png.exists():
            png = media_dir / "demo-other.png"
        if not png.exists():
            return None
        mid = client.upload_public_image(tokens[f"owner_{org_key}"], orgs[org_key]["id"], png)
        uploaded_media[entity_key] = mid
        return mid

    # 7. Provision 48 Service Offerings + Coverage + Publish
    offerings: dict[str, dict[str, Any]] = {}
    off_cache: dict[str, dict[str, dict[str, Any]]] = {}
    for ok, org in orgs.items():
        if org["type"] == "COMMERCE":
            continue
        cur = _items(
            client.request(
                "GET",
                f"/api/v1/services?providerId={org['id']}&includeInactive=true&page=1&size=100",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            )
        )
        off_cache[ok] = {o["name"]: o for o in cur}

    for off_cfg in biz["serviceOfferings"]:
        ok = off_cfg["orgKey"]
        org = orgs[ok]
        owner_tok = tokens[f"owner_{ok}"]
        existing = off_cache[ok].get(off_cfg["name"])
        if existing is None:
            thumb_id = upload_media_for_entity(f"off:{off_cfg['key']}", ok, "AC" if "AC" in off_cfg["category"] else "OTHER")
            created = client.request(
                "POST",
                "/api/v1/services",
                owner_tok,
                org_id=org["id"],
                body={
                    "providerId": org["id"],
                    "name": off_cfg["name"],
                    "category": off_cfg["category"],
                    "description": f"Dịch vụ {off_cfg['name']} do {org['name']} thực hiện theo quy chuẩn HomeCare.",
                    "shortDescription": off_cfg["name"],
                    "basePrice": off_cfg["basePrice"],
                    "estimatedDurationMinutes": off_cfg["durationMinutes"],
                    "active": False,
                    "priceType": off_cfg["priceType"],
                    "inspectionFee": off_cfg["inspectionFee"],
                    "workmanshipDurationDays": 14,
                    "thumbnailMediaId": thumb_id,
                },
            )["data"]
            client.request(
                "PUT",
                f"/api/v1/services/{created['id']}/coverage",
                owner_tok,
                org_id=org["id"],
                body={
                    "areas": [
                        {"locationCode": org["provinceCode"], "level": "PROVINCE", "active": True},
                        {"locationCode": org["wardCode"], "level": "WARD", "active": True},
                    ]
                },
            )
            try:
                created = client.request(
                    "POST", f"/api/v1/services/{created['id']}/publish", owner_tok, org_id=org["id"]
                )["data"]
            except GatewayHttpError:
                pass
            existing = created
            off_cache[ok][existing["name"]] = existing
        if not existing.get("active"):
            try:
                existing = client.request(
                    "PATCH",
                    f"/api/v1/services/{existing['id']}",
                    owner_tok,
                    org_id=org["id"],
                    body={"active": True},
                )["data"]
            except GatewayHttpError:
                pass
        offerings[off_cfg["key"]] = {
            "id": existing["id"],
            "orgKey": ok,
            "providerId": org["id"],
            "category": existing["category"],
            "priceType": existing.get("priceType"),
            "publicationStatus": existing.get("publicationStatus"),
        }

    # 8. Provision 160 Products (CRITICAL: ONLY set initialStock when newly created!)
    products: dict[str, dict[str, Any]] = {}
    prod_cache: dict[str, dict[str, dict[str, Any]]] = {}
    for ok, org in orgs.items():
        if org["type"] == "SERVICE":
            continue
        prod_cache[ok] = {}
        page = 1
        while True:
            cur = _items(
                client.request(
                    "GET",
                    f"/api/v1/products?merchantId={org['id']}&includeInactive=true&page={page}&size=100",
                    tokens[f"owner_{ok}"],
                    org_id=org["id"],
                )
            )
            for p in cur:
                prod_cache[ok][p["sku"]] = p
            if len(cur) < 100:
                break
            page += 1

    newly_created_products = 0
    for prod_cfg in biz["products"]:
        ok = prod_cfg["orgKey"]
        org = orgs[ok]
        owner_tok = tokens[f"owner_{ok}"]
        existing = prod_cache[ok].get(prod_cfg["sku"])
        if existing is None:
            img_id = upload_media_for_entity(f"prod:{prod_cfg['sku']}", ok, prod_cfg["category"])
            created = client.request(
                "POST",
                "/api/v1/products",
                owner_tok,
                org_id=org["id"],
                body={
                    "merchantId": org["id"],
                    "sku": prod_cfg["sku"],
                    "name": prod_cfg["name"],
                    "category": prod_cfg["category"],
                    "brand": prod_cfg["brand"],
                    "model": prod_cfg["model"],
                    "productType": prod_cfg["productType"],
                    "warrantyMonths": prod_cfg["warrantyMonths"],
                    "returnWindowDays": prod_cfg["returnWindowDays"],
                    "description": f"{prod_cfg['name']} — mã {prod_cfg['model']}, cung cấp bởi {org['name']}.",
                    "unitPrice": prod_cfg["unitPrice"],
                    "status": "ACTIVE",
                    "deviceEligibility": prod_cfg["deviceEligibility"],
                    "warrantyStartTrigger": prod_cfg["warrantyStartTrigger"],
                    "installable": prod_cfg["installable"],
                    "imageMediaId": img_id,
                },
            )["data"]
            created = client.request(
                "PATCH",
                f"/api/v1/products/{created['id']}/inventory",
                owner_tok,
                org_id=org["id"],
                body={"availableQty": prod_cfg["initialStock"]},
            )["data"]
            existing = created
            prod_cache[ok][existing["sku"]] = existing
            newly_created_products += 1
        products[prod_cfg["key"]] = {
            "id": existing["id"],
            "sku": existing["sku"],
            "orgKey": ok,
            "merchantId": org["id"],
            "unitPrice": existing["unitPrice"],
            "availableQty": existing["availableQty"],
            "installable": existing["installable"],
        }

    # 9. Provision 24 Households + 72 Appliances + Warranties + Maintenance Schedules + Care History
    households: dict[str, dict[str, Any]] = {}
    devices: dict[str, dict[str, Any]] = {}
    today = date.today()
    for hh_cfg in biz["households"]:
        cust_key = hh_cfg["ownerKey"]
        cust_tok = tokens[cust_key]
        existing_hhs = _items(client.request("GET", "/api/v1/households?page=1&size=50", cust_tok))
        hh = next((h for h in existing_hhs if h.get("name") == hh_cfg["name"]), None)
        if hh is None:
            hh = client.request(
                "POST",
                "/api/v1/households",
                cust_tok,
                body={
                    "name": hh_cfg["name"],
                    "address": hh_cfg["address"]["line"],
                    "timezone": "Asia/Ho_Chi_Minh",
                },
            )["data"]
        households[hh_cfg["key"]] = {"id": hh["id"], "ownerKey": cust_key, "name": hh["name"]}

        existing_devs = {
            d.get("serialNumber"): d
            for d in _items(client.request("GET", "/api/v1/devices?page=1&size=50", cust_tok))
        }
        for dev_cfg in hh_cfg["devices"]:
            dev = existing_devs.get(dev_cfg["serial"])
            if dev is None:
                dev = client.request(
                    "POST",
                    "/api/v1/devices",
                    cust_tok,
                    body={
                        "householdId": hh["id"],
                        "name": dev_cfg["name"],
                        "deviceType": dev_cfg["deviceType"],
                        "brand": dev_cfg["brand"],
                        "model": dev_cfg["model"],
                        "serialNumber": dev_cfg["serial"],
                        "purchaseDate": (today - timedelta(days=120)).isoformat(),
                    },
                )["data"]
                dev_id = dev["id"]
                client.request(
                    "POST",
                    f"/api/v1/devices/{dev_id}/warranties",
                    cust_tok,
                    body={
                        "providerName": f"Bảo hành {dev_cfg['brand']} Việt Nam",
                        "startsOn": (today - timedelta(days=120)).isoformat(),
                        "endsOn": (today + timedelta(days=245)).isoformat(),
                        "notes": "Hồ sơ bảo hành thiết bị mẫu HomeCare Demo",
                    },
                )
                client.request(
                    "POST",
                    f"/api/v1/devices/{dev_id}/maintenance-schedules",
                    cust_tok,
                    body={
                        "title": "Bảo dưỡng định kỳ 6 tháng",
                        "cadenceMonths": 6,
                        "dueOn": (today + timedelta(days=15)).isoformat(),
                        "reminderEnabled": True,
                    },
                )
                client.request(
                    "POST",
                    f"/api/v1/devices/{dev_id}/care-history",
                    cust_tok,
                    body={
                        "careType": "MAINTENANCE",
                        "title": "Kiểm tra & vệ sinh định kỳ ban đầu",
                    },
                )
            devices[dev_cfg["key"]] = {
                "id": dev["id"],
                "householdId": hh["id"],
                "ownerKey": cust_key,
                "deviceType": dev["deviceType"],
                "brand": dev["brand"],
                "model": dev["model"],
                "serialNumber": dev["serialNumber"],
            }

    persisted_counts = {
        "serviceCategories": len(service_categories),
        "organizations": len(orgs),
        "technicians": len(technicians),
        "serviceOfferings": len(offerings),
        "products": len(products),
        "newlyCreatedProductsThisRun": newly_created_products,
        "households": len(households),
        "devices": len(devices),
        "uploadedMediaAssets": len(uploaded_media),
    }

    return {
        "datasetVersion": biz["datasetVersion"],
        "dataset": biz["dataset"],
        "provisionedAtUtc": datetime.now(timezone.utc).isoformat(),
        "gatewayUrl": gateway_url,
        "identities": identities,
        "serviceCategories": service_categories,
        "organizations": orgs,
        "technicians": technicians,
        "serviceOfferings": offerings,
        "products": products,
        "households": households,
        "devices": devices,
        "uploadedMedia": uploaded_media,
        "persistedCounts": persisted_counts,
    }


def main() -> int:
    e2e_dir = Path(__file__).resolve().parent.parent
    biz_seed_path = e2e_dir / "fixtures" / "demo" / "demo-business-seed.json"
    media_dir = e2e_dir / "fixtures" / "demo" / "media"
    target_env = os.environ.get("DEMO_TARGET_ENV", "DEV")
    gateway_url = os.environ.get("DEMO_GATEWAY_URL", "http://127.0.0.1:8080")
    jwks_url = os.environ.get("DEMO_JWKS_URL", "http://127.0.0.1:18090")
    validate_approved_demo_target(gateway_url, jwks_url, target_env)
    out_path = Path(
        os.environ.get("DEMO_RESOLVED_SEED_PATH", str(e2e_dir / "reports" / "demo" / "resolved-demo-seed.json"))
    )
    existing = json.loads(out_path.read_text(encoding="utf-8")) if out_path.exists() else None
    resolved = provision_demo(biz_seed_path, media_dir, gateway_url, jwks_url, existing)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(resolved, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"DEMO SEED OK ({target_env}): {json.dumps(resolved['persistedCounts'])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
