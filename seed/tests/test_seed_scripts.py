"""Regression tests for HomeCare seed validation, target/manifest guards, idempotency, and crash recovery.

Uses stdlib unittest only (zero external dependencies). Run with:
  python -m unittest discover -s seed/tests -v
"""

from __future__ import annotations

import copy
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any
from unittest.mock import patch

API_ROOT = Path(__file__).resolve().parents[2]
SEED_SCRIPTS = API_ROOT / "seed" / "scripts"
E2E_SCRIPTS = API_ROOT / "e2e" / "scripts"
for p in (SEED_SCRIPTS, E2E_SCRIPTS):
    if str(p) not in sys.path:
        sys.path.insert(0, str(p))

from demo_journeys import run_journeys  # noqa: E402
from dev_backup_restore import (  # noqa: E402
    acquire_dev_seed_lock,
    audit_seed_media,
    clean_dev_reset,
    cleanup_seed_media,
    create_dev_backup,
    list_backups,
    restore_dev_backup,
    verify_backup_integrity,
)
from e2e_seed import GatewayHttpError  # noqa: E402
from seed_dev import (
    demo_service_scope,  # noqa: E402
    DevAuthBlockedError,
    SeedClient,
    TargetConfig,
    build_supabase_headers,
    build_target_config_from_env,
    is_modern_supabase_key,
    provision_demo,
    validate_manifest_binding,
    validate_target_config,
    verify_live_dataset,
)
from validate_catalog import (  # noqa: E402
    validate_business_seed,
    validate_catalog_snapshot,
)


class FakeGatewayClient:
    """In-memory fake SeedClient simulating HomeCare Gateway state for repeatability & crash recovery tests."""

    def __init__(self, *, fail_on: dict[tuple[str, str], int] | None = None) -> None:
        self.gateway_url = "http://127.0.0.1:18080"
        self.fail_on = dict(fail_on or {})
        self.calls: list[tuple[str, str]] = []
        self.service_categories: list[dict[str, Any]] = []
        self.orgs: list[dict[str, Any]] = []
        self.members: dict[str, list[dict[str, Any]]] = {}
        self.techs: dict[str, list[dict[str, Any]]] = {}
        self.schedules: dict[str, dict[str, Any]] = {}
        self.offerings: dict[str, list[dict[str, Any]]] = {}
        self.products: dict[str, list[dict[str, Any]]] = {}
        self.households: dict[str, list[dict[str, Any]]] = {}
        self.devices: dict[str, list[dict[str, Any]]] = {}
        self.warranties: dict[str, list[dict[str, Any]]] = {}
        self.maint_schedules: dict[str, list[dict[str, Any]]] = {}
        self.care_history: dict[str, list[dict[str, Any]]] = {}
        self.orders: dict[str, dict[str, Any]] = {}
        self.bookings: dict[str, dict[str, Any]] = {}
        self.returns: dict[str, list[dict[str, Any]]] = {}
        self.upload_calls: list[str] = []
        self._seq = 0

    def _next_id(self, prefix: str) -> str:
        self._seq += 1
        return f"{prefix}-{self._seq:04d}"

    def mint_token(self, identity: dict[str, Any]) -> tuple[str, str]:
        return f"sub-{identity['key']}", f"tok-{identity['key']}"

    def upload_public_image(
        self, token: str, org_id: str, png_path: Path, *, purpose: str = "PUBLIC_IMAGE"
    ) -> str:
        self.upload_calls.append(f"{org_id}:{png_path.name}")
        return self._next_id("media")

    def request(
        self,
        method: str,
        path: str,
        token: str | None = None,
        *,
        org_id: str | None = None,
        body: dict[str, Any] | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> dict[str, Any]:
        self.calls.append((method, path))
        for (m, pat), status in self.fail_on.items():
            if m == method and pat in path:
                raise GatewayHttpError(status, path, f"Injected HTTP {status}")

        if method == "GET" and path.startswith("/api/v1/service-categories"):
            return {"data": self.service_categories}
        if method == "POST" and path == "/api/v1/admin/service-categories":
            cat = {**(body or {}), "id": self._next_id("cat")}
            self.service_categories.append(cat)
            return {"data": cat}
        if method == "GET" and path == "/api/v1/organizations/my":
            return {"data": [o for o in self.orgs if o.get("_ownerTok") == token]}
        if method == "POST" and path == "/api/v1/organizations":
            org = {**(body or {}), "id": self._next_id("org"), "_ownerTok": token}
            self.orgs.append(org)
            self.members[org["id"]] = []
            self.techs[org["id"]] = []
            self.offerings[org["id"]] = []
            self.products[org["id"]] = []
            return {"data": org}
        if (
            method == "POST"
            and path == "/api/v1/organizations/current/verification/submit"
        ):
            return {"data": {"status": "PENDING_REVIEW"}}
        if (
            method == "POST"
            and "/api/v1/admin/organizations/" in path
            and path.endswith("/approve")
        ):
            oid = path.split("/")[5]
            for o in self.orgs:
                if o["id"] == oid:
                    o["verificationStatus"] = "APPROVED"
                    return {"data": o}
            return {
                "data": {"id": oid, "type": "BOTH", "verificationStatus": "APPROVED"}
            }
        if method == "GET" and path.startswith("/api/v1/organizations/current/members"):
            return {"data": {"items": self.members.get(org_id or "", [])}}
        if method == "POST" and path == "/api/v1/organizations/current/members":
            self.members.setdefault(org_id or "", []).append(body or {})
            return {"data": body or {}}
        if method == "GET" and path.startswith("/api/v1/technicians?"):
            return {"data": {"items": list(self.techs.get(org_id or "", []))}}
        if method == "POST" and path == "/api/v1/technicians":
            t = {**(body or {}), "id": self._next_id("tech")}
            self.techs.setdefault(org_id or "", []).append(t)
            return {"data": t}
        if method == "GET" and path.endswith("/weekly-schedules"):
            tid = path.split("/")[4]
            return {"data": {"currentRule": self.schedules.get(tid)}}
        if method == "PUT" and path.endswith("/weekly-schedules"):
            tid = path.split("/")[4]
            self.schedules[tid] = body or {}
            return {"data": body or {}}
        if method == "GET" and path.startswith("/api/v1/services?"):
            return {"data": {"items": self.offerings.get(org_id or "", [])}}
        if method == "POST" and path == "/api/v1/services":
            if (body or {}).get("thumbnailMediaId") == "media-stale":
                raise GatewayHttpError(409, path, "MEDIA_ALREADY_ATTACHED_OR_STALE")
            off = {
                **(body or {}),
                "id": self._next_id("off"),
                "publicationStatus": "DRAFT",
                "active": False,
            }
            self.offerings.setdefault(org_id or "", []).append(off)
            return {"data": off}
        if method == "PUT" and path.endswith("/coverage"):
            return {"data": {"ok": True}}
        if method == "POST" and path.endswith("/publish"):
            oid = path.split("/")[4]
            for lst in self.offerings.values():
                for o in lst:
                    if o["id"] == oid:
                        o["publicationStatus"] = "PUBLISHED"
                        return {"data": o}
        if method == "PATCH" and path.startswith("/api/v1/services/"):
            oid = path.split("/")[4]
            for lst in self.offerings.values():
                for o in lst:
                    if o["id"] == oid:
                        o.update(body or {})
                        return {"data": o}
        if method == "GET" and path.startswith("/api/v1/products?"):
            return {"data": {"items": self.products.get(org_id or "", [])}}
        if method == "POST" and path == "/api/v1/products":
            if (body or {}).get("imageMediaId") == "media-stale":
                raise GatewayHttpError(409, path, "MEDIA_ALREADY_ATTACHED_OR_STALE")
            p = {
                **(body or {}),
                "id": self._next_id("prod"),
                "availableQty": 0,
                "reservedQty": 0,
            }
            self.products.setdefault(org_id or "", []).append(p)
            return {"data": p}
        if method == "PATCH" and path.endswith("/inventory"):
            pid = path.split("/")[4]
            for lst in self.products.values():
                for p in lst:
                    if p["id"] == pid:
                        p["availableQty"] = (body or {})["availableQty"]
                        return {"data": p}
        if method == "PATCH" and path.startswith("/api/v1/products/"):
            pid = path.split("/")[4]
            for lst in self.products.values():
                for p in lst:
                    if p["id"] == pid:
                        p.update(body or {})
                        return {"data": p}
        if method == "GET" and path.startswith("/api/v1/households"):
            return {"data": {"items": self.households.get(token or "", [])}}
        if method == "POST" and path == "/api/v1/households":
            h = {**(body or {}), "id": self._next_id("hh")}
            self.households.setdefault(token or "", []).append(h)
            return {"data": h}
        if method == "GET" and path.startswith("/api/v1/devices?"):
            return {"data": {"items": self.devices.get(token or "", [])}}
        if method == "POST" and path == "/api/v1/devices":
            d = {**(body or {}), "id": self._next_id("dev")}
            self.devices.setdefault(token or "", []).append(d)
            return {"data": d}
        if method == "GET" and "/warranties" in path:
            did = path.split("/")[4]
            return {"data": {"items": self.warranties.get(did, [])}}
        if method == "POST" and "/warranties" in path:
            did = path.split("/")[4]
            self.warranties.setdefault(did, []).append(body or {})
            return {"data": body or {}}
        if method == "GET" and "/maintenance-schedules" in path:
            did = path.split("/")[4]
            return {"data": {"items": self.maint_schedules.get(did, [])}}
        if method == "POST" and "/maintenance-schedules" in path:
            did = path.split("/")[4]
            self.maint_schedules.setdefault(did, []).append(body or {})
            return {"data": body or {}}
        if method == "GET" and "/care-history" in path:
            did = path.split("/")[4]
            return {"data": {"items": self.care_history.get(did, [])}}
        if method == "POST" and "/care-history" in path:
            did = path.split("/")[4]
            self.care_history.setdefault(did, []).append(body or {})
            return {"data": body or {}}
        if (
            method == "GET"
            and path.startswith("/api/v1/orders/")
            and path.endswith("/returns")
        ):
            oid = path.split("/")[4]
            return {"data": {"items": self.returns.get(oid, [])}}
        if method == "GET" and path.startswith("/api/v1/orders/"):
            oid = path.split("/")[4]
            if oid not in self.orders:
                raise GatewayHttpError(404, path, "not found")
            return {"data": self.orders[oid]}
        if method == "GET" and path.startswith("/api/v1/bookings/"):
            bid = path.split("/")[4]
            if bid not in self.bookings:
                raise GatewayHttpError(404, path, "not found")
            return {"data": self.bookings[bid]}
        if method == "POST" and path.startswith("/api/v1/products/") and path.endswith("/reviews"):
            return {"data": {"id": self._next_id("rev"), **(body or {})}}
        if method == "POST" and path == "/api/v1/admin/service-reviews/resync-product-rating":
            return {"data": {"ok": True}}
        if method == "GET" and path.startswith("/api/v1/admin/credential-types"):
            return {"data": getattr(self, "credential_types", [])}
        if method == "GET" and path == "/api/v1/providers/current/credentials":
            creds = getattr(self, "org_credentials", {})
            return {"data": creds.get(org_id or "", [])}
        if method == "POST" and path.startswith("/api/v1/providers/current/credentials/"):
            ct_id = path.split("/")[-1]
            creds = getattr(self, "org_credentials", None)
            if creds is None:
                creds = {}
                self.org_credentials = creds
            cred = {
                "id": self._next_id("cred"),
                "credentialTypeId": ct_id,
                "status": "PENDING",
                **(body or {}),
            }
            creds.setdefault(org_id or "", []).append(cred)
            return {"data": cred}
        if method == "POST" and path.startswith("/api/v1/admin/credentials/") and path.endswith("/verify"):
            cid = path.split("/")[5]
            for lst in getattr(self, "org_credentials", {}).values():
                for c in lst:
                    if c["id"] == cid:
                        c["status"] = (body or {}).get("decision", "VERIFIED")
                        return {"data": c}
            raise GatewayHttpError(404, path, "not found")
        raise AssertionError(f"Unhandled fake endpoint: {method} {path}")


def _minimal_business_fixture() -> dict[str, Any]:
    return {
        "datasetVersion": "1.0.0",
        "dataset": "TEST_MINIMAL",
        "identities": [
            {
                "key": "demoAdmin",
                "role": "ADMIN",
                "email": "admin@homecare.test",
                "fullName": "Admin",
            },
            {
                "key": "owner_org1",
                "role": "ORGANIZATION",
                "orgKey": "org1",
                "orgRole": "ORG_OWNER",
                "email": "owner@homecare.test",
                "fullName": "Owner",
            },
            {
                "key": "tech_01",
                "role": "TECHNICIAN",
                "orgKey": "org1",
                "orgRole": "ORG_TECHNICIAN",
                "email": "tech1@homecare.test",
                "fullName": "Tech 1",
                "skills": ["AC_CLEANING_MAINTENANCE"],
            },
            {
                "key": "cust_01",
                "role": "CUSTOMER",
                "email": "cust1@homecare.test",
                "fullName": "Cust 1",
            },
        ],
        "serviceCategories": [
            {"code": "AC_CLEANING_MAINTENANCE", "name": "Vệ sinh máy lạnh"}
        ],
        "organizations": [
            {
                "key": "org1",
                "name": "Điện Lạnh Demo",
                "type": "BOTH",
                "legalEntityType": "COMPANY",
                "taxCode": "0319999001",
                "phone": "0909000001",
                "city": "TP. Hồ Chí Minh",
                "specialty": "Điện lạnh",
                "email": "org1@homecare.test",
                "address": {"line": "123 Lê Lợi"},
                "provinceCode": "79",
                "wardCode": "26734",
            }
        ],
        "serviceOfferings": [
            {
                "key": "off_1",
                "orgKey": "org1",
                "category": "AC_CLEANING_MAINTENANCE",
                "name": "Vệ sinh máy lạnh Inverter",
                "basePrice": 200000,
                "durationMinutes": 60,
                "priceType": "FIXED",
                "inspectionFee": 0,
            }
        ],
        "products": [
            {
                "key": "prod_1",
                "orgKey": "org1",
                "sku": "DEMO-PRT-001",
                "name": "Lọc gió máy lạnh",
                "category": "AC",
                "brand": "Daikin",
                "model": "ATKC25",
                "productType": "SMALL_PART",
                "warrantyMonths": 6,
                "returnWindowDays": 7,
                "unitPrice": 150000,
                "initialStock": 50,
                "deviceEligibility": "NONE",
                "warrantyStartTrigger": "DELIVERY_DATE",
                "installable": False,
            }
        ],
        "households": [
            {
                "key": "hh_01",
                "ownerKey": "cust_01",
                "name": "Nhà Cust 1",
                "address": {"line": "123 Lê Lợi"},
                "devices": [
                    {
                        "key": "dev_01_1",
                        "name": "Máy lạnh Daikin",
                        "deviceType": "AC",
                        "brand": "Daikin",
                        "model": "ATKC25",
                        "serial": "SN-TEST-001",
                    }
                ],
            }
        ],
    }


class SeedCatalogAndGuardsTest(unittest.TestCase):
    def test_service_scope_distinguishes_survey_from_fixed_work(self):
        data = json.loads((API_ROOT / "seed/fixtures/demo-business-seed.json").read_text(encoding="utf-8"))
        for offer in data["serviceOfferings"]:
            scope = demo_service_scope(offer)
            self.assertTrue(scope["excludedWork"])
            self.assertEqual("gửi báo giá" in scope["includedWork"], offer["priceType"] == "QUOTE_REQUIRED")

    def test_demo_offerings_have_matching_provider_skill(self) -> None:
        data = json.loads((API_ROOT / "seed/fixtures/demo-business-seed.json").read_text(encoding="utf-8"))
        skills = {(t["orgKey"], skill) for t in data["identities"] for skill in t.get("skills", [])}
        for off in data["serviceOfferings"]:
            self.assertIn((off["orgKey"], off["category"]), skills, off["key"])

    def test_valid_frozen_catalog_passes_strict_provenance(self) -> None:
        snap = json.loads(
            (API_ROOT / "seed" / "catalog" / "catalog-snapshot.json").read_text(
                encoding="utf-8"
            )
        )
        self.assertEqual(validate_catalog_snapshot(snap), [])

    def test_invalid_provenance_homepage_urls_are_rejected(self) -> None:
        snap = json.loads(
            (API_ROOT / "seed" / "catalog" / "catalog-snapshot.json").read_text(
                encoding="utf-8"
            )
        )
        # 1. Synthetic entry with retailer homepage URL must fail
        bad_syn = copy.deepcopy(snap)
        syn_model = next(
            m
            for m in bad_syn["models"]
            if m["provenance"]["factOrigin"] == "SYNTHETIC_DEMO"
        )
        syn_model["provenance"]["sourceUrl"] = "https://www.dienmayxanh.com/"
        errs_syn = validate_catalog_snapshot(bad_syn)
        self.assertTrue(
            any(
                "SYNTHETIC_DEMO must not set provenance.sourceUrl" in e
                for e in errs_syn
            )
        )

        # 2. Verified public entry with bare homepage URL must fail
        bad_pub = copy.deepcopy(snap)
        pub_model = next(
            m
            for m in bad_pub["models"]
            if m["provenance"]["factOrigin"] == "VERIFIED_PUBLIC_CATALOG"
        )
        pub_model["provenance"]["sourceUrl"] = "https://www.dienmayxanh.com/"
        errs_pub = validate_catalog_snapshot(bad_pub)
        self.assertTrue(any("non-homepage" in e for e in errs_pub))

    def test_unsafe_target_overrides_rejected(self) -> None:
        # PROD forbidden
        with self.assertRaises(RuntimeError):
            validate_target_config(
                TargetConfig(
                    "PROD",
                    "http://127.0.0.1:8080",
                    "supabase-dev",
                    "https://x.supabase.co/auth/v1",
                    "prod",
                )
            )
        # DEV without explicit HOMECARE_DEV_SEED_APPROVED=true
        with self.assertRaises(RuntimeError):
            validate_target_config(
                TargetConfig(
                    "DEV",
                    "http://127.0.0.1:8080",
                    "supabase-dev",
                    "https://devproj.supabase.co/auth/v1",
                    "homecare-dev",
                    supabase_url="https://devproj.supabase.co",
                    supabase_anon_key="anon",
                    supabase_service_role_key="srv",
                    dev_user_password="pw",
                ),
                env_map={},
            )
        # DEV missing Supabase credentials -> DevAuthBlockedError (never falls back to fake TEST JWTs)
        with self.assertRaises(DevAuthBlockedError):
            validate_target_config(
                TargetConfig(
                    "DEV", "http://127.0.0.1:8080", "supabase-dev", "", "homecare-dev"
                ),
                env_map={"HOMECARE_DEV_SEED_APPROVED": "true"},
            )
        # DEV + local-jwks (fake TEST JWTs on DEV) rejected
        with self.assertRaises(RuntimeError):
            validate_target_config(
                TargetConfig(
                    "DEV",
                    "http://127.0.0.1:8080",
                    "local-jwks",
                    "http://127.0.0.1:18090/auth/v1",
                    "homecare-dev",
                    jwks_url="http://127.0.0.1:18090",
                ),
                env_map={"HOMECARE_DEV_SEED_APPROVED": "true"},
            )
        # DEV + TEST port 18080 rejected
        with self.assertRaises(RuntimeError):
            validate_target_config(
                TargetConfig(
                    "DEV",
                    "http://127.0.0.1:18080",
                    "supabase-dev",
                    "https://devproj.supabase.co/auth/v1",
                    "homecare-dev",
                    supabase_url="https://devproj.supabase.co",
                    supabase_anon_key="anon",
                    supabase_service_role_key="srv",
                    dev_user_password="pw",
                ),
                env_map={"HOMECARE_DEV_SEED_APPROVED": "true"},
            )
        # TEST + DEV port 8080 rejected
        with self.assertRaises(RuntimeError):
            validate_target_config(
                TargetConfig(
                    "TEST",
                    "http://127.0.0.1:8080",
                    "local-jwks",
                    "http://127.0.0.1:18090/auth/v1",
                    "homecare-e2e",
                    jwks_url="http://127.0.0.1:18090",
                )
            )
        # DEV with unapproved Supabase project ref (valid .supabase.co suffix but wrong project!)
        with self.assertRaises(RuntimeError) as ctx_ref:
            validate_target_config(
                TargetConfig(
                    "DEV",
                    "http://127.0.0.1:8080",
                    "supabase-dev",
                    "https://rogueproj1234567890.supabase.co/auth/v1",
                    "homecare-dev",
                    supabase_url="https://rogueproj1234567890.supabase.co",
                    approved_supabase_project_ref="approveddev123456789",
                    supabase_anon_key="anon",
                    supabase_service_role_key="srv",
                    dev_user_password="pw",
                ),
                env_map={"HOMECARE_DEV_SEED_APPROVED": "true"},
            )
        self.assertIn("approved DEV Supabase project", str(ctx_ref.exception))

        # TEST + Supabase issuer rejected
        with self.assertRaises(RuntimeError):
            validate_target_config(
                TargetConfig(
                    "TEST",
                    "http://127.0.0.1:18080",
                    "local-jwks",
                    "https://devproj.supabase.co/auth/v1",
                    "homecare-e2e",
                    jwks_url="http://127.0.0.1:18090",
                )
            )

    def test_manifest_target_mismatch_rejected(self) -> None:
        test_cfg = TargetConfig(
            "TEST",
            "http://127.0.0.1:18080",
            "local-jwks",
            "http://127.0.0.1:18090/auth/v1",
            "homecare-e2e",
            jwks_url="http://127.0.0.1:18090",
        )
        dev_cfg = TargetConfig(
            "DEV",
            "http://127.0.0.1:8080",
            "supabase-dev",
            "https://devproj.supabase.co/auth/v1",
            "homecare-dev",
            supabase_url="https://devproj.supabase.co",
            supabase_anon_key="anon",
            supabase_service_role_key="srv",
            dev_user_password="pw",
        )
        # Missing targetBinding rejected
        with self.assertRaises(RuntimeError):
            validate_manifest_binding(
                {"gatewayUrl": "http://127.0.0.1:18080"}, test_cfg
            )
        # DEV manifest reused in TEST rejected
        with self.assertRaises(RuntimeError):
            validate_manifest_binding({"targetBinding": dev_cfg.binding()}, test_cfg)
        # Matching binding accepted
        validate_manifest_binding({"targetBinding": test_cfg.binding()}, test_cfg)


class SeedIdempotencyAndRecoveryTest(unittest.TestCase):
    def _test_cfg(self) -> TargetConfig:
        return TargetConfig(
            "TEST",
            "http://127.0.0.1:18080",
            "local-jwks",
            "http://127.0.0.1:18090/auth/v1",
            "homecare-e2e",
            jwks_url="http://127.0.0.1:18090",
        )

    def test_seed_repeatability_preserves_consumed_inventory(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            biz_path.write_text(
                json.dumps(_minimal_business_fixture()), encoding="utf-8"
            )
            media_dir = API_ROOT / "seed" / "media"

            m1 = provision_demo(biz_path, media_dir, cfg, None, client=fake)
            self.assertEqual(m1["persistedCounts"]["newlyCreatedProductsThisRun"], 1)
            self.assertEqual(m1["products"]["prod_1"]["availableQty"], 50)
            self.assertTrue(m1["products"]["prod_1"]["inventoryInitialized"])

            # Simulate real customer order consuming 8 units of stock (50 -> 42)
            org_id = m1["organizations"]["org1"]["id"]
            fake.products[org_id][0]["availableQty"] = 42

            # Rerun seed: 0 duplicates AND consumed stock MUST remain 42!
            m2 = provision_demo(biz_path, media_dir, cfg, m1, client=fake)
            self.assertEqual(m2["persistedCounts"]["newlyCreatedProductsThisRun"], 0)
            self.assertEqual(
                m2["persistedCounts"]["recoveredInventoryProductsThisRun"], 0
            )
            self.assertEqual(m2["products"]["prod_1"]["availableQty"], 42)
            self.assertEqual(len(fake.products[org_id]), 1)
            self.assertEqual(len(fake.offerings[org_id]), 1)

    def test_interrupted_seed_recovery_resumes_missing_steps_only(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            biz_path.write_text(
                json.dumps(_minimal_business_fixture()), encoding="utf-8"
            )
            media_dir = API_ROOT / "seed" / "media"

            # Pre-seed partial interrupted state:
            # 1) Org exists; offering created as DRAFT+inactive (crash before coverage/publish/activate)
            # 2) Product created with availableQty=0 (crash before PATCH /inventory)
            # 3) Device created without warranty/schedule/care-history (crash right after POST /devices)
            fake.orgs.append(
                {
                    "id": "org-pre",
                    "name": "Điện Lạnh Demo",
                    "type": "BOTH",
                    "_ownerTok": "tok-owner_org1",
                }
            )
            fake.members["org-pre"] = []
            fake.techs["org-pre"] = []
            fake.offerings["org-pre"] = [
                {
                    "id": "off-pre",
                    "name": "Vệ sinh máy lạnh Inverter",
                    "category": "AC_CLEANING_MAINTENANCE",
                    "priceType": "FIXED",
                    "publicationStatus": "DRAFT",
                    "active": False,
                }
            ]
            fake.products["org-pre"] = [
                {
                    "id": "prod-pre",
                    "sku": "DEMO-PRT-001",
                    "unitPrice": 150000,
                    "availableQty": 0,
                    "reservedQty": 0,
                    "installable": False,
                }
            ]
            fake.households["tok-cust_01"] = [{"id": "hh-pre", "name": "Nhà Cust 1"}]
            fake.devices["tok-cust_01"] = [
                {
                    "id": "dev-pre",
                    "householdId": "hh-pre",
                    "deviceType": "AC",
                    "brand": "Daikin",
                    "model": "ATKC25",
                    "serialNumber": "SN-TEST-001",
                }
            ]

            # 1) Sold-out product with missing manifest MUST NOT be replenished!
            recovered_no_manifest = provision_demo(
                biz_path, media_dir, cfg, None, client=fake
            )
            self.assertEqual(
                recovered_no_manifest["persistedCounts"]["publishedActiveOfferings"], 1
            )
            self.assertEqual(
                recovered_no_manifest["persistedCounts"][
                    "recoveredInventoryProductsThisRun"
                ],
                0,
            )
            self.assertEqual(
                recovered_no_manifest["products"]["prod_1"]["availableQty"], 0
            )
            self.assertEqual(len(fake.warranties["dev-pre"]), 1)
            self.assertEqual(len(fake.maint_schedules["dev-pre"]), 1)
            self.assertEqual(len(fake.care_history["dev-pre"]), 1)

            # 2) Authoritative PENDING_INIT checkpoint + explicit recovery opt-in DOES initialize stock once
            pending_manifest = copy.deepcopy(recovered_no_manifest)
            pending_manifest["products"]["prod_1"]["inventoryState"] = "PENDING_INIT"
            with patch.dict(
                os.environ, {"SEED_ALLOW_EXPLICIT_INVENTORY_RECOVERY": "true"}
            ):
                recovered_explicit = provision_demo(
                    biz_path, media_dir, cfg, pending_manifest, client=fake
                )
            self.assertEqual(
                recovered_explicit["persistedCounts"][
                    "recoveredInventoryProductsThisRun"
                ],
                1,
            )
            self.assertEqual(
                recovered_explicit["products"]["prod_1"]["availableQty"], 50
            )

    def test_stale_media_id_triggers_fresh_upload_recovery(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            biz_path.write_text(
                json.dumps(_minimal_business_fixture()), encoding="utf-8"
            )
            media_dir = Path(td) / "media"
            media_dir.mkdir()
            png_1x1 = (
                b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
                b"\x08\x06\x00\x00\x00\x1f\x15c4\x00\x00\x00\rIDATx\x9cc`\x00\x00"
                b"\x00\x02\x00\x01H\xaf\xa4q\x00\x00\x00\x00IEND\xaeB`\x82"
            )
            (media_dir / "demo-ac.png").write_bytes(png_1x1)
            (media_dir / "demo-other.png").write_bytes(png_1x1)
            stale_manifest = {
                "targetBinding": cfg.binding(),
                "uploadedMedia": {"off:off_1": "media-stale"},
                "products": {},
            }
            res = provision_demo(
                biz_path, media_dir, cfg, stale_manifest, client=fake
            )
            self.assertNotEqual(res["uploadedMedia"]["off:off_1"], "media-stale")
            self.assertEqual(res["persistedCounts"]["serviceOfferings"], 1)
            self.assertEqual(res["persistedCounts"]["products"], 1)

    def test_unexpected_500_error_is_not_swallowed(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient(fail_on={("POST", "/publish"): 500})
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            biz_path.write_text(
                json.dumps(_minimal_business_fixture()), encoding="utf-8"
            )
            with self.assertRaises(GatewayHttpError) as ctx:
                provision_demo(
                    biz_path, API_ROOT / "seed" / "media", cfg, None, client=fake
                )
            self.assertEqual(ctx.exception.status, 500)

    def test_journey_repeatability_and_500_not_swallowed(self) -> None:
        cfg = self._test_cfg()
        # Build a minimal seed manifest + prev journey manifest with 1 persisted order and verify 500 is NOT swallowed
        seed_manifest = {
            "datasetVersion": "1.0.0",
            "targetBinding": cfg.binding(),
            "identities": {
                f"cust_{i:02d}": {
                    "key": f"cust_{i:02d}",
                    "role": "CUSTOMER",
                    "email": f"c{i}@homecare.test",
                }
                for i in range(1, 14)
            },
            "organizations": {
                "orgSgAc": {"id": "org-1", "provinceCode": "79", "wardCode": "26734"}
            },
            "products": {
                "p1": {
                    "id": "prod-1",
                    "sku": "DEMO-PRT-1",
                    "orgKey": "orgSgAc",
                    "installable": False,
                }
            },
            "serviceOfferings": {},
            "devices": {},
        }
        prev_manifest = {
            "targetBinding": cfg.binding(),
            "journeys": {"cod_cancel_01": {"orderId": "ord-1", "status": "CANCELLED"}},
        }
        fake = FakeGatewayClient(fail_on={("GET", "/api/v1/orders/ord-1"): 500})
        with self.assertRaises(GatewayHttpError) as ctx:
            run_journeys(seed_manifest, cfg, prev_manifest, client=fake)
        self.assertEqual(ctx.exception.status, 500)

    def test_recovery_after_completed_refund_does_not_repeat_refund(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        # Simulate ALL earlier journeys persisted + cod_partial_return_admin_takeover completed REFUNDED
        # BEFORE manifest was saved (manifest lost for cod_partial_return_admin_takeover!)
        fake.orders["ord-c1"] = {"id": "ord-c1", "status": "CANCELLED"}
        fake.orders["ord-c2"] = {"id": "ord-c2", "status": "CANCELLED"}
        for i in range(1, 7):
            fake.orders[f"ord-d{i}"] = {"id": f"ord-d{i}", "status": "DELIVERED"}
        fake.orders["ord-fr"] = {"id": "ord-fr", "status": "CANCELLED"}
        fake.orders["ord-fd"] = {"id": "ord-fd", "status": "CANCELLED"}
        fake.orders["ord-vnp"] = {"id": "ord-vnp", "status": "CANCELLED"}
        for i in range(1, 7):
            fake.bookings[f"bk-{i}"] = {"id": f"bk-{i}", "status": "ASSIGNED"}
        # Order for cod_partial_return_admin_takeover already DELIVERED + return already REFUNDED
        fake.orders["ord-tk"] = {
            "id": "ord-tk",
            "status": "DELIVERED",
            "totalAmount": 300000,
            "lines": [{"id": "line-tk"}],
        }
        fake.returns["ord-tk"] = [
            {"id": "ret-tk", "status": "COMPLETED", "refundStatus": "REFUNDED", "version": 4}
        ]
        orig_request = fake.request

        def _request_with_idempotent_order(method: str, path: str, token: str | None = None, **kw: Any) -> dict[str, Any]:
            if method == "POST" and path == "/api/v1/orders":
                return {"data": fake.orders["ord-tk"]}
            return orig_request(method, path, token, **kw)

        fake.request = _request_with_idempotent_order  # type: ignore[method-assign]

        seed_manifest = {
            "datasetVersion": "1.0.0",
            "targetBinding": cfg.binding(),
            "identities": {
                "demoAdmin": {"key": "demoAdmin", "role": "ADMIN", "email": "admin@homecare.test"},
                "owner_orgSgAc": {"key": "owner_orgSgAc", "role": "ORGANIZATION", "email": "owner@homecare.test"},
                "orgAdmin_orgSgAc": {"key": "orgAdmin_orgSgAc", "role": "ORGANIZATION", "email": "oadmin@homecare.test"},
                **{f"cust_{i:02d}": {"key": f"cust_{i:02d}", "role": "CUSTOMER", "email": f"c{i}@homecare.test"} for i in range(1, 14)},
            },
            "organizations": {"orgSgAc": {"id": "org-1", "provinceCode": "79", "wardCode": "26734"}},
            "products": {"p1": {"id": "prod-1", "sku": "DEMO-PRT-1", "orgKey": "orgSgAc", "installable": False}},
            "serviceOfferings": {},
            "devices": {},
        }
        prev_manifest = {
            "targetBinding": cfg.binding(),
            "journeys": {
                "cod_cancel_01": {"orderId": "ord-c1", "status": "CANCELLED"},
                "cod_cancel_02": {"orderId": "ord-c2", "status": "CANCELLED"},
                **{f"cod_delivered_{i:02d}": {"orderId": f"ord-d{i}", "status": "DELIVERED"} for i in range(1, 7)},
                "cod_failed_resellable": {"orderId": "ord-fr", "status": "CANCELLED"},
                "cod_failed_damaged": {"orderId": "ord-fd", "status": "CANCELLED"},
                "vnpay_sandbox_url_01": {"orderId": "ord-vnp", "status": "CANCELLED"},
                **{f"booking_fixed_{i:02d}": {"bookingId": f"bk-{i}", "status": "ASSIGNED"} for i in range(1, 7)},
            },
        }
        res = run_journeys(seed_manifest, cfg, prev_manifest, client=fake)
        self.assertEqual(res["journeys"]["cod_partial_return_admin_takeover"]["lastRunAction"], "REUSED_EXISTING")
        self.assertEqual(res["journeys"]["cod_partial_return_admin_takeover"]["refundStatus"], "REFUNDED")
        self.assertEqual(res["summary"]["createdThisRun"], 0)
        # Ensure neither POST /returns nor confirm-manual-refund was called!
        self.assertFalse(any(m == "POST" and "/returns" in p for m, p in fake.calls))

        # Add J01 to the same resumed TEST dataset and replay its checkpoint.
        seed_manifest["serviceOfferings"]["off_01"] = {
            "id": "ac", "category": "AC_CLEANING_MAINTENANCE", "orgKey": "orgSgAc",
            "priceType": "FIXED", "publicationStatus": "PUBLISHED",
        }
        posts = []

        def with_booking(method, path, token=None, **kw):
            if method == "GET" and path in ("/api/v1/bookings?page=1&size=50", "/api/v1/locations/79/wards"):
                return {"data": []}
            if method == "GET" and path == "/api/v1/addresses":
                return {"data": [{"locationCode": "26734", "id": "addr"}]}
            if method == "POST" and path == "/api/v1/bookings":
                posts.append(kw["body"])
                fake.bookings["j01"] = {"id": "j01", "status": "ASSIGNED"}
                return {"data": fake.bookings["j01"]}
            return _request_with_idempotent_order(method, path, token, **kw)

        fake.request = with_booking
        first = run_journeys(seed_manifest, cfg, res, client=fake)
        second = run_journeys(seed_manifest, cfg, first, client=fake)
        self.assertEqual(len(posts), 1)
        self.assertNotIn("deviceId", posts[0])
        self.assertEqual(posts[0]["deviceType"], "AC")
        self.assertEqual(second["journeys"]["booking_no_device"]["lastRunAction"], "REUSED_EXISTING")

    def test_interrupted_after_return_creation_resumes_without_duplicate_return(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        fake.orders["ord-c1"] = {"id": "ord-c1", "status": "CANCELLED"}
        fake.orders["ord-c2"] = {"id": "ord-c2", "status": "CANCELLED"}
        for i in range(1, 7):
            fake.orders[f"ord-d{i}"] = {"id": f"ord-d{i}", "status": "DELIVERED"}
        fake.orders["ord-fr"] = {"id": "ord-fr", "status": "CANCELLED"}
        fake.orders["ord-fd"] = {"id": "ord-fd", "status": "CANCELLED"}
        fake.orders["ord-vnp"] = {"id": "ord-vnp", "status": "CANCELLED"}
        for i in range(1, 7):
            fake.bookings[f"bk-{i}"] = {"id": f"bk-{i}", "status": "ASSIGNED"}
        fake.orders["ord-tk"] = {
            "id": "ord-tk",
            "status": "DELIVERED",
            "totalAmount": 300000,
            "lines": [{"id": "line-tk"}],
        }
        # Prior run created the return (already RECEIVED) then crashed before claim/takeover/confirm!
        fake.returns["ord-tk"] = [
            {"id": "ret-existing", "status": "RECEIVED", "refundStatus": "PENDING", "receivedAt": "2026-12-14T10:00:00Z", "version": 2}
        ]
        orig_request = fake.request

        def _resume_request(method: str, path: str, token: str | None = None, **kw: Any) -> dict[str, Any]:
            if method == "POST" and path == "/api/v1/orders":
                return {"data": fake.orders["ord-tk"]}
            if method == "POST" and path.endswith("/claim-manual-refund"):
                if token == "tok-orgAdmin_orgSgAc":
                    raise GatewayHttpError(403, path, "ORG_ADMIN_FORBIDDEN")
                return {"data": {"claimVersion": 1}}
            if method == "POST" and path.endswith("/takeover-manual-refund"):
                return {"data": {"claimVersion": 2}}
            if method == "POST" and path.endswith("/confirm-manual-refund"):
                return {"data": {"refundStatus": "REFUNDED"}}
            return orig_request(method, path, token, **kw)

        fake.request = _resume_request  # type: ignore[method-assign]

        seed_manifest = {
            "datasetVersion": "1.0.0",
            "targetBinding": cfg.binding(),
            "identities": {
                "demoAdmin": {"key": "demoAdmin", "role": "ADMIN", "email": "admin@homecare.test"},
                "owner_orgSgAc": {"key": "owner_orgSgAc", "role": "ORGANIZATION", "email": "owner@homecare.test"},
                "orgAdmin_orgSgAc": {"key": "orgAdmin_orgSgAc", "role": "ORGANIZATION", "email": "oadmin@homecare.test"},
                **{f"cust_{i:02d}": {"key": f"cust_{i:02d}", "role": "CUSTOMER", "email": f"c{i}@homecare.test"} for i in range(1, 14)},
            },
            "organizations": {"orgSgAc": {"id": "org-1", "provinceCode": "79", "wardCode": "26734"}},
            "products": {"p1": {"id": "prod-1", "sku": "DEMO-PRT-1", "orgKey": "orgSgAc", "installable": False}},
            "serviceOfferings": {},
            "devices": {},
        }
        prev_manifest = {
            "targetBinding": cfg.binding(),
            "journeys": {
                "cod_cancel_01": {"orderId": "ord-c1", "status": "CANCELLED"},
                "cod_cancel_02": {"orderId": "ord-c2", "status": "CANCELLED"},
                **{f"cod_delivered_{i:02d}": {"orderId": f"ord-d{i}", "status": "DELIVERED"} for i in range(1, 7)},
                "cod_failed_resellable": {"orderId": "ord-fr", "status": "CANCELLED"},
                "cod_failed_damaged": {"orderId": "ord-fd", "status": "CANCELLED"},
                "vnpay_sandbox_url_01": {"orderId": "ord-vnp", "status": "CANCELLED"},
                **{f"booking_fixed_{i:02d}": {"bookingId": f"bk-{i}", "status": "ASSIGNED"} for i in range(1, 7)},
            },
        }
        with patch("demo_journeys._upload_private_evidence", return_value="proof-1"):
            res = run_journeys(seed_manifest, cfg, prev_manifest, client=fake)
        self.assertEqual(res["journeys"]["cod_partial_return_admin_takeover"]["returnId"], "ret-existing")
        self.assertEqual(res["journeys"]["cod_partial_return_admin_takeover"]["refundStatus"], "REFUNDED")
        # Must NOT have created a duplicate return or re-approved/re-received!
        self.assertFalse(any(m == "POST" and "/lines/" in p and p.endswith("/returns") for m, p in fake.calls))
        self.assertFalse(any(m == "POST" and p.endswith("/resolve") for m, p in fake.calls))
        self.assertFalse(any(m == "POST" and p.endswith("/receive") for m, p in fake.calls))


class DevBackupAndRestoreTest(unittest.TestCase):
    def _dev_cfg(self, ref: str = "approveddev123456789") -> TargetConfig:
        return TargetConfig(
            target_env="DEV",
            gateway_url="http://127.0.0.1:8080",
            auth_mode="supabase-dev",
            auth_issuer=f"https://{ref}.supabase.co/auth/v1",
            runtime_identity="homecare-dev",
            supabase_url=f"https://{ref}.supabase.co",
            approved_supabase_project_ref=ref,
            supabase_anon_key="anon-key",
            supabase_service_role_key="service-role-key",
            dev_user_password="dev-password",
        )

    def _dev_env(self) -> dict[str, str]:
        return {
            "HOMECARE_DEV_SEED_APPROVED": "true",
            "DEV_BACKUP_DATABASES": "household_db,commerce_db",
            "DEV_POSTGRES_CONTAINER": "postgres",
            "DEV_POSTGRES_USER": "postgres",
            "DEV_REDIS_CONTAINER": "redis",
        }

    def test_wrong_env_and_unapproved_supabase_ref_rejected(self) -> None:
        test_cfg = TargetConfig(
            "TEST",
            "http://127.0.0.1:18080",
            "local-jwks",
            "http://127.0.0.1:18090/auth/v1",
            "homecare-e2e",
            jwks_url="http://127.0.0.1:18090",
        )
        with tempfile.TemporaryDirectory() as td:
            bdir = Path(td) / "backups"
            smanifest = Path(td) / "resolved-dev-seed.json"
            with self.assertRaises(RuntimeError):
                create_dev_backup(
                    "baseline-v1",
                    test_cfg,
                    backups_dir=bdir,
                    seed_manifest_path=smanifest,
                    env_map=self._dev_env(),
                )
            bad_ref_cfg = TargetConfig(
                target_env="DEV",
                gateway_url="http://127.0.0.1:8080",
                auth_mode="supabase-dev",
                auth_issuer="https://wrongref123456789012.supabase.co/auth/v1",
                runtime_identity="homecare-dev",
                supabase_url="https://wrongref123456789012.supabase.co",
                approved_supabase_project_ref="approveddev123456789",
                supabase_anon_key="anon",
                supabase_service_role_key="srv",
                dev_user_password="pw",
            )
            with self.assertRaises(RuntimeError):
                create_dev_backup(
                    "baseline-v1",
                    bad_ref_cfg,
                    backups_dir=bdir,
                    seed_manifest_path=smanifest,
                    env_map=self._dev_env(),
                )

    def test_restore_refused_without_confirm_or_missing_or_corrupted_or_mismatched(
        self,
    ) -> None:
        cfg = self._dev_cfg()
        with tempfile.TemporaryDirectory() as td:
            bdir = Path(td) / "backups"
            smanifest = Path(td) / "resolved-dev-seed.json"
            smanifest.write_text(
                json.dumps(
                    {
                        "identities": {
                            "cust_01": {
                                "sub": "11111111-1111-1111-1111-111111111111",
                                "email": "cust1@homecare.test",
                                "role": "CUSTOMER",
                            }
                        },
                        "uploadedMedia": {"prod:SKU-1": "media-1"},
                    }
                ),
                encoding="utf-8",
            )

            with self.assertRaises(RuntimeError) as ctx_conf:
                restore_dev_backup(
                    "baseline-v1",
                    cfg,
                    confirm_dev_restore=False,
                    backups_dir=bdir,
                    seed_manifest_path=smanifest,
                    env_map=self._dev_env(),
                )
            self.assertIn("ConfirmDevRestore", str(ctx_conf.exception))

            with self.assertRaises(FileNotFoundError):
                restore_dev_backup(
                    "does-not-exist",
                    cfg,
                    confirm_dev_restore=True,
                    backups_dir=bdir,
                    seed_manifest_path=smanifest,
                    env_map=self._dev_env(),
                )

            def fake_cmd(
                args: list[str], *, input_bytes: bytes | None = None
            ) -> subprocess.CompletedProcess[bytes]:
                if args[:2] == ["docker", "inspect"]:
                    return subprocess.CompletedProcess(args, 0, b"true\n", b"")
                if "pg_dump" in args:
                    return subprocess.CompletedProcess(
                        args, 0, f"PGDMP-{args[-1]}".encode(), b""
                    )
                if "psql" in args:
                    return subprocess.CompletedProcess(args, 0, b"V12\n", b"")
                if args[:2] == ["docker", "ps"]:
                    return subprocess.CompletedProcess(args, 0, b"postgres\nredis\n", b"")
                return subprocess.CompletedProcess(args, 0, b"OK\n", b"")

            m = create_dev_backup(
                "baseline-v1",
                cfg,
                backups_dir=bdir,
                seed_manifest_path=smanifest,
                env_map=self._dev_env(),
                run_cmd=fake_cmd,
            )
            self.assertEqual(
                m["authUserMapping"]["cust_01"]["sub"],
                "11111111-1111-1111-1111-111111111111",
            )
            self.assertNotIn("dev-password", json.dumps(m))
            self.assertEqual(len(list_backups(bdir)), 1)

            other_cfg = self._dev_cfg(ref="otherdevproj98765432")
            with self.assertRaises(RuntimeError) as ctx_mm:
                verify_backup_integrity(bdir / "baseline-v1", other_cfg)
            self.assertIn("Manifest target mismatch", str(ctx_mm.exception))

            (bdir / "baseline-v1" / "commerce_db.dump").write_bytes(b"CORRUPTED")
            with self.assertRaises(RuntimeError) as ctx_sha:
                verify_backup_integrity(bdir / "baseline-v1", cfg)
            self.assertIn("integrity check FAILED", str(ctx_sha.exception))

    def test_restore_blocks_running_writers_and_creates_rollback_when_stopped(
        self,
    ) -> None:
        cfg = self._dev_cfg()
        with tempfile.TemporaryDirectory() as td:
            bdir = Path(td) / "backups"
            smanifest = Path(td) / "resolved-dev-seed.json"
            smanifest.write_text(
                json.dumps(
                    {
                        "identities": {
                            "cust_01": {
                                "sub": "11111111-1111-1111-1111-111111111111",
                                "email": "cust1@homecare.test",
                                "role": "CUSTOMER",
                            }
                        }
                    }
                ),
                encoding="utf-8",
            )
            recorded_cmds: list[list[str]] = []
            writers_running = True

            def fake_cmd(
                args: list[str], *, input_bytes: bytes | None = None
            ) -> subprocess.CompletedProcess[bytes]:
                recorded_cmds.append(args)
                if args[:2] == ["docker", "inspect"]:
                    return subprocess.CompletedProcess(args, 0, b"true\n", b"")
                if "pg_dump" in args:
                    return subprocess.CompletedProcess(
                        args, 0, f"PGDMP-{args[-1]}".encode(), b""
                    )
                if "psql" in args:
                    return subprocess.CompletedProcess(args, 0, b"V12\n", b"")
                if args[:2] == ["docker", "ps"]:
                    out = (
                        b"postgres\nredis\napi-gateway\nbooking-service\n"
                        if writers_running
                        else b"postgres\nredis\n"
                    )
                    return subprocess.CompletedProcess(args, 0, out, b"")
                return subprocess.CompletedProcess(args, 0, b"OK\n", b"")

            create_dev_backup(
                "baseline-v1",
                cfg,
                backups_dir=bdir,
                seed_manifest_path=smanifest,
                env_map=self._dev_env(),
                run_cmd=fake_cmd,
            )

            with self.assertRaises(RuntimeError) as ctx_w:
                restore_dev_backup(
                    "baseline-v1",
                    cfg,
                    confirm_dev_restore=True,
                    backups_dir=bdir,
                    seed_manifest_path=smanifest,
                    env_map=self._dev_env(),
                    run_cmd=fake_cmd,
                )
            self.assertIn("Stop DEV application writers", str(ctx_w.exception))

            writers_running = False
            res = restore_dev_backup(
                "baseline-v1",
                cfg,
                confirm_dev_restore=True,
                backups_dir=bdir,
                seed_manifest_path=smanifest,
                env_map=self._dev_env(),
                run_cmd=fake_cmd,
            )
            self.assertEqual(res["restoredDatabases"], ["household_db", "commerce_db"])
            self.assertTrue(res["supabaseAuthUsersPreserved"])
            self.assertEqual(res["preservedAuthUserCount"], 1)
            self.assertTrue(res["redisCacheInvalidated"])
            self.assertTrue(
                (bdir / res["rollbackBackup"] / "backup-manifest.json").exists()
            )
            self.assertEqual(sum(1 for c in recorded_cmds if "pg_restore" in c), 2)


class TestSupabaseModernKeyCompatibility(unittest.TestCase):
    """Regression tests for modern sb_publishable_/sb_secret_ keys, legacy fallbacks, and headers."""

    def _base_dev_env(self) -> dict[str, str]:
        return {
            "SEED_TARGET_ENV": "DEV",
            "HOMECARE_DEV_SEED_APPROVED": "true",
            "SEED_GATEWAY_URL": "http://127.0.0.1:8080",
            "SEED_RUNTIME_IDENTITY": "homecare-dev",
            "DEV_APPROVED_SUPABASE_PROJECT_REF": "devproj1234567890abcd",
            "DEV_DEMO_USER_PASSWORD": "local-dev-password",
        }

    def test_modern_dev_keys_resolve_and_pass_validation(self) -> None:
        env = {
            **self._base_dev_env(),
            "DEV_SUPABASE_URL": "https://devproj1234567890abcd.supabase.co",
            "DEV_SUPABASE_PUBLISHABLE_KEY": "sb_publishable_dev_pub_key",
            "DEV_SUPABASE_SECRET_KEY": "sb_secret_dev_sec_key",
        }
        cfg = build_target_config_from_env(env)
        validate_target_config(cfg, env_map=env)
        self.assertEqual(cfg.effective_publishable_key, "sb_publishable_dev_pub_key")
        self.assertEqual(cfg.effective_secret_key, "sb_secret_dev_sec_key")

    def test_precedence_dev_modern_over_dev_legacy_over_standard_supabase(self) -> None:
        # 1. Standard SUPABASE_* fallback when DEV_SUPABASE_* unset
        env_std = {
            **self._base_dev_env(),
            "SUPABASE_URL": "https://devproj1234567890abcd.supabase.co",
            "SUPABASE_PUBLISHABLE_KEY": "sb_publishable_std",
            "SUPABASE_SECRET_KEY": "sb_secret_std",
            "SUPABASE_JWT_ISSUER": "https://devproj1234567890abcd.supabase.co/auth/v1",
        }
        cfg_std = build_target_config_from_env(env_std)
        validate_target_config(cfg_std, env_map=env_std)
        self.assertEqual(cfg_std.effective_publishable_key, "sb_publishable_std")
        self.assertEqual(cfg_std.effective_secret_key, "sb_secret_std")

        # 2. Legacy DEV_SUPABASE_ANON_KEY / SERVICE_ROLE_KEY beat SUPABASE_*
        env_legacy = {
            **env_std,
            "DEV_SUPABASE_ANON_KEY": "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoiYW5vbiJ9.sig",
            "DEV_SUPABASE_SERVICE_ROLE_KEY": "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoic2VydmljZV9yb2xlIn0.sig",
        }
        cfg_legacy = build_target_config_from_env(env_legacy)
        validate_target_config(cfg_legacy, env_map=env_legacy)
        self.assertEqual(
            cfg_legacy.effective_publishable_key,
            "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoiYW5vbiJ9.sig",
        )
        self.assertEqual(
            cfg_legacy.effective_secret_key,
            "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoic2VydmljZV9yb2xlIn0.sig",
        )

        # 3. Preferred DEV_SUPABASE_PUBLISHABLE_KEY / SECRET_KEY beat legacy DEV_SUPABASE_*
        env_modern = {
            **env_legacy,
            "DEV_SUPABASE_PUBLISHABLE_KEY": "sb_publishable_preferred",
            "DEV_SUPABASE_SECRET_KEY": "sb_secret_preferred",
        }
        cfg_modern = build_target_config_from_env(env_modern)
        validate_target_config(cfg_modern, env_map=env_modern)
        self.assertEqual(cfg_modern.effective_publishable_key, "sb_publishable_preferred")
        self.assertEqual(cfg_modern.effective_secret_key, "sb_secret_preferred")

    def test_headers_omit_bearer_for_modern_keys_and_preserve_for_jwt(self) -> None:
        self.assertTrue(is_modern_supabase_key("sb_publishable_abc"))
        self.assertTrue(is_modern_supabase_key("sb_secret_xyz"))
        self.assertFalse(is_modern_supabase_key("eyJhbGciOiJIUzI1NiJ9.payload.sig"))

        modern_admin = build_supabase_headers("sb_secret_xyz", bearer="sb_secret_xyz")
        self.assertEqual(modern_admin["apikey"], "sb_secret_xyz")
        self.assertNotIn("Authorization", modern_admin)

        modern_pub = build_supabase_headers("sb_publishable_abc", bearer="sb_publishable_abc")
        self.assertEqual(modern_pub["apikey"], "sb_publishable_abc")
        self.assertNotIn("Authorization", modern_pub)

        user_jwt_with_modern_key = build_supabase_headers(
            "sb_publishable_abc", bearer="eyJhbGciOiJFUzI1NiJ9.user.sig"
        )
        self.assertEqual(user_jwt_with_modern_key["apikey"], "sb_publishable_abc")
        self.assertEqual(
            user_jwt_with_modern_key["Authorization"],
            "Bearer eyJhbGciOiJFUzI1NiJ9.user.sig",
        )

        legacy_admin = build_supabase_headers(
            "eyJhbGciOiJIUzI1NiJ9.srv.sig", bearer="eyJhbGciOiJIUzI1NiJ9.srv.sig"
        )
        self.assertEqual(legacy_admin["apikey"], "eyJhbGciOiJIUzI1NiJ9.srv.sig")
        self.assertEqual(
            legacy_admin["Authorization"], "Bearer eyJhbGciOiJIUzI1NiJ9.srv.sig"
        )

    def test_missing_credentials_raises_dev_auth_blocked_without_leaking_values(self) -> None:
        env = {
            **self._base_dev_env(),
            "DEV_SUPABASE_URL": "https://devproj1234567890abcd.supabase.co",
            "DEV_SUPABASE_PUBLISHABLE_KEY": "sb_publishable_only_one",
            # Missing secret key
        }
        cfg = build_target_config_from_env(env)
        with self.assertRaises(DevAuthBlockedError) as ctx:
            validate_target_config(cfg, env_map=env)
        msg = str(ctx.exception)
        self.assertIn("DEV_SUPABASE_SECRET_KEY", msg)
        self.assertNotIn("sb_publishable_only_one", msg)

    def test_seed_client_sends_modern_secret_key_via_apikey_only(self) -> None:
        env = {
            **self._base_dev_env(),
            "DEV_SUPABASE_URL": "https://devproj1234567890abcd.supabase.co",
            "DEV_SUPABASE_PUBLISHABLE_KEY": "sb_publishable_test",
            "DEV_SUPABASE_SECRET_KEY": "sb_secret_test",
        }
        cfg = build_target_config_from_env(env)
        client = SeedClient(cfg)
        captured_headers: list[dict[str, str]] = []

        class _FakeResp:
            def __init__(self, payload: dict[str, Any]) -> None:
                self._payload = payload

            def read(self) -> bytes:
                return json.dumps(self._payload).encode("utf-8")

            def __enter__(self) -> _FakeResp:
                return self

            def __exit__(self, *args: Any) -> None:
                return None

        def fake_urlopen(req: Any, timeout: int = 15) -> _FakeResp:
            captured_headers.append(dict(req.header_items()))
            if "/admin/users" in req.full_url:
                return _FakeResp({"users": [{"id": "user-uuid-1", "email": "demo@example.test"}]})
            return _FakeResp({"access_token": "eyJ.real.jwt"})

        with patch("urllib.request.urlopen", side_effect=fake_urlopen):
            sub, tok = client.mint_token(
                {"key": "demo", "email": "demo@example.test", "role": "CUSTOMER"}
            )
        self.assertEqual(sub, "user-uuid-1")
        self.assertEqual(tok, "eyJ.real.jwt")
        self.assertEqual(len(captured_headers), 2)
        admin_hdrs = {k.lower(): v for k, v in captured_headers[0].items()}
        login_hdrs = {k.lower(): v for k, v in captured_headers[1].items()}
        self.assertEqual(admin_hdrs.get("apikey"), "sb_secret_test")
        self.assertNotIn("authorization", admin_hdrs)
        self.assertEqual(login_hdrs.get("apikey"), "sb_publishable_test")
        self.assertNotIn("authorization", login_hdrs)


class TestDatasetV2ValidationResetAndMediaAudit(unittest.TestCase):
    """Regression tests for Dataset V2 duplicate-offering guard, clean reset, locks, verify, and media audit."""

    def _dev_cfg_and_env(self) -> tuple[TargetConfig, dict[str, str]]:
        env = {
            "SEED_TARGET_ENV": "DEV",
            "HOMECARE_DEV_SEED_APPROVED": "true",
            "SEED_GATEWAY_URL": "http://127.0.0.1:8080",
            "SEED_RUNTIME_IDENTITY": "homecare-dev",
            "DEV_APPROVED_SUPABASE_PROJECT_REF": "devproj1234567890abcd",
            "DEV_SUPABASE_URL": "https://devproj1234567890abcd.supabase.co",
            "DEV_SUPABASE_PUBLISHABLE_KEY": "sb_publishable_test",
            "DEV_SUPABASE_SECRET_KEY": "sb_secret_test",
            "DEV_DEMO_USER_PASSWORD": "local-dev-password",
            "DEV_BACKUP_DATABASES": "household_db,commerce_db",
        }
        return build_target_config_from_env(env), env

    def test_duplicate_logical_offerings_and_uncovered_categories_rejected(self) -> None:
        cat = json.loads((API_ROOT / "seed" / "catalog" / "catalog-snapshot.json").read_text(encoding="utf-8"))
        biz = json.loads((API_ROOT / "seed" / "fixtures" / "demo-business-seed.json").read_text(encoding="utf-8"))
        # Baseline V2 passes with 0 errors
        self.assertEqual(validate_catalog_snapshot(cat), [])
        self.assertEqual(validate_business_seed(biz, cat, set(), set()), [])

        # Inject duplicate (orgKey, name) with different key
        bad_biz = copy.deepcopy(biz)
        dup = copy.deepcopy(bad_biz["serviceOfferings"][0])
        dup["key"] = "off_dup_test"
        bad_biz["serviceOfferings"].append(dup)
        errs = validate_business_seed(bad_biz, cat, set(), set())
        self.assertTrue(any("duplicate logical offering" in e for e in errs))

        # Remove all offerings of one category -> uncovered category error
        bad_cat_biz = copy.deepcopy(biz)
        bad_cat_biz["serviceOfferings"] = [
            o for o in bad_cat_biz["serviceOfferings"] if o["category"] != "EMERGENCY_HOME_REPAIR"
        ]
        errs2 = validate_business_seed(bad_cat_biz, cat, set(), set())
        self.assertTrue(any("EMERGENCY_HOME_REPAIR" in e for e in errs2))

    def test_clean_reset_guards_rollback_archive_and_lock(self) -> None:
        cfg, env = self._dev_cfg_and_env()
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            bdir = root / "backups"
            smanifest = root / "resolved-dev-seed.json"
            jmanifest = root / "demo-journeys-manifest.json"
            lock_path = root / ".dev-seed.lock"
            smanifest.write_text(json.dumps({"targetBinding": cfg.binding(), "identities": {}, "uploadedMedia": {"k1": "m1"}}), encoding="utf-8")
            jmanifest.write_text(json.dumps({"targetBinding": cfg.binding(), "journeys": {"j1": {}}}), encoding="utf-8")

            # Refused without confirmation
            with self.assertRaises(RuntimeError):
                clean_dev_reset(cfg, confirm_dev_reset=False, backups_dir=bdir, seed_manifest_path=smanifest, env_map=env)

            # Concurrent lock blocks second caller
            with acquire_dev_seed_lock(lock_path, "reset"):
                with self.assertRaises(RuntimeError) as lock_ctx:
                    with acquire_dev_seed_lock(lock_path, "provision"):
                        pass
                self.assertIn("currently active", str(lock_ctx.exception))

            recorded_sql: list[str] = []

            def fake_cmd(args: list[str], *, input_bytes: bytes | None = None) -> subprocess.CompletedProcess[bytes]:
                if args[:2] == ["docker", "inspect"]:
                    return subprocess.CompletedProcess(args, 0, b"true\n", b"")
                if args[:2] == ["docker", "ps"]:
                    return subprocess.CompletedProcess(args, 0, b"postgres\nredis\n", b"")
                if "pg_dump" in args:
                    return subprocess.CompletedProcess(args, 0, f"PGDMP-{args[-1]}".encode(), b"")
                if "psql" in args:
                    recorded_sql.extend(args[i + 1] for i, tok in enumerate(args[:-1]) if tok == "-c")
                    return subprocess.CompletedProcess(args, 0, b"V12\n", b"")
                return subprocess.CompletedProcess(args, 0, b"OK\n", b"")

            res = clean_dev_reset(
                cfg,
                confirm_dev_reset=True,
                backups_dir=bdir,
                seed_manifest_path=smanifest,
                journeys_manifest_path=jmanifest,
                env_map=env,
                run_cmd=fake_cmd,
            )
            self.assertEqual(res["resetDatabases"], ["household_db", "commerce_db"])
            self.assertTrue(res["supabaseAuthUsersPreserved"])
            self.assertTrue(res["remoteAiDatabasePreserved"])
            self.assertFalse(smanifest.exists())
            self.assertFalse(jmanifest.exists())
            self.assertEqual(len(res["archivedManifests"]), 2)
            self.assertTrue((bdir / res["rollbackBackup"] / "backup-manifest.json").exists())
            self.assertTrue(any("DROP DATABASE IF EXISTS household_db" in s for s in recorded_sql))

    def test_media_audit_dry_run_cleanup_and_live_verify(self) -> None:
        cfg, env = self._dev_cfg_and_env()
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            bdir = root / "backups"
            smanifest = root / "resolved-dev-seed.json"
            smanifest.write_text(
                json.dumps(
                    {
                        "datasetVersion": "2.0.0",
                        "targetBinding": cfg.binding(),
                        "serviceCategories": {"AC": {"id": "c1"}},
                        "serviceOfferings": {"off_01": {"id": "o1"}, "off_02": {"id": "o2"}},
                        "products": {"p1": {"id": "prod1"}},
                        "uploadedMedia": {"k1": "media-live-1"},
                    }
                ),
                encoding="utf-8",
            )
            media_dir = root / "media"
            media_dir.mkdir()
            png_1x1 = (
                b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
                b"\x08\x06\x00\x00\x00\x1f\x15c4\x00\x00\x00\rIDATx\x9cc`\x00\x00"
                b"\x00\x02\x00\x01H\xaf\xa4q\x00\x00\x00\x00IEND\xaeB`\x82"
            )
            for idx in range(10):
                (media_dir / f"demo-{idx}.png").write_bytes(png_1x1)
            audit = audit_seed_media(
                cfg,
                seed_manifest_path=smanifest,
                backups_dir=bdir,
                media_dir=media_dir,
                env_map=env,
            )
            self.assertEqual(audit["mode"], "READ_ONLY_AUDIT")
            self.assertEqual(audit["activeSeedManifestMediaCount"], 1)
            self.assertGreaterEqual(audit["localMediaFiles"], 10)

            cleanup = cleanup_seed_media(
                cfg,
                seed_manifest_path=smanifest,
                backups_dir=bdir,
                media_dir=media_dir,
                dry_run=True,
                env_map=env,
            )
            self.assertTrue(cleanup["dryRun"])
            self.assertEqual(cleanup["deletedCount"], 0)

            class _FakeVerifyClient:
                def request(self, method: str, path: str, *args: Any, **kwargs: Any) -> dict[str, Any]:
                    if "/services" in path:
                        return {"data": {"items": [{"id": "o1"}, {"id": "o2"}], "pagination": {"totalItems": 2}}}
                    if "/products" in path:
                        return {"data": {"items": [{"id": "prod1"}], "pagination": {"totalItems": 1}}}
                    return {"data": [{"code": "AC"}]}

            v_ok = verify_live_dataset(cfg, smanifest, client=_FakeVerifyClient(), env_map=env)
            self.assertEqual(v_ok["verificationStatus"], "LIVE_VERIFIED")
            self.assertEqual(v_ok["counts"]["uniquePersistedOfferings"], 2)
            manifest = json.loads(smanifest.read_text(encoding="utf-8"))
            manifest["products"] = {"p": {"id": "prod1", "merchantId": "merchant1",
                                          "installable": True, "installationOfferingId": "o1",
                                          "expectedInstallCategory": "AC", "defaultInstallCategory": "AC"}}

            class MerchantClient(_FakeVerifyClient):
                def request(self, method, path, *args, **kwargs):
                    if path == "/api/v1/products/prod1":
                        return {"data": dict(manifest["products"]["p"])}
                    if path.startswith("/api/v1/services/affiliated?"):
                        return {"data": [{"id": "o1", "priceType": "FIXED", "category": "AC"}] if path.endswith("=merchant1") else []}
                    return super().request(method, path, *args, **kwargs)

            for merchant, category, expected in [("merchant1", "AC", 1), ("merchant2", "AC", 0),
                                                 ("merchant1", None, 0), ("merchant1", "FAN", 0)]:
                manifest["products"]["p"]["defaultInstallCategory"] = category
                manifest["products"]["p"]["merchantId"] = merchant
                smanifest.write_text(json.dumps(manifest), encoding="utf-8")
                result = verify_live_dataset(cfg, smanifest, client=MerchantClient(), env_map=env)
                self.assertEqual(result["counts"]["verifiedInstallationLinks"], expected)
                self.assertEqual(result["verificationStatus"], "LIVE_VERIFIED" if expected else "FAILED")



class TestDirectExternalProductImages(unittest.TestCase):
    def _test_cfg(self) -> TargetConfig:
        return TargetConfig(
            "TEST",
            "http://127.0.0.1:18080",
            "local-jwks",
            "http://127.0.0.1:18090/auth/v1",
            "homecare-e2e",
            jwks_url="http://127.0.0.1:18090",
        )

    def test_direct_external_url_provisioning_fallback_and_idempotency(self) -> None:
        from seed_dev import load_verified_catalog_image_urls

        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        verified_url = "https://www.daikin.com.vn/media/catalog/product/01_ftkz_2535_1_1.png"
        biz = _minimal_business_fixture()
        biz["products"][0]["catalogModelKey"] = "ac-daikin-ftkz25vvmv"
        biz["products"].append(
            {
                **biz["products"][0],
                "key": "prod_fallback",
                "sku": "DEMO-PRT-002",
                "name": "Linh kiện tổng hợp không có ảnh ngoài",
                "catalogModelKey": "synthetic-fallback-model",
            }
        )
        snap = {
            "datasetVersion": "2.1.0",
            "collectedAtUtc": "2026-12-15T11:20:00Z",
            "models": [
                {
                    "key": "ac-daikin-ftkz25vvmv",
                    "brand": "Daikin",
                    "model": "FTKZ25VVMV",
                    "name": "Daikin FTKZ25VVMV",
                    "deviceCategory": "AC",
                    "imageUrl": verified_url,
                    "imageSourcePageUrl": "https://www.daikin.com.vn/shop/san-pham/loai-2-dan-roi/ftkz25vvmv",
                    "imageVerificationStatus": "VERIFIED_EXACT_MODEL",
                    "imageUsageRights": "OFFICIAL_MANUFACTURER_PUBLIC_CATALOG",
                    "provenance": {
                        "factOrigin": "VERIFIED_PUBLIC_CATALOG",
                        "sourceUrl": "https://www.daikin.com.vn/shop/san-pham/loai-2-dan-roi/ftkz25vvmv",
                        "collectedAtUtc": "2026-12-15T11:20:00Z",
                    },
                },
                {
                    "key": "synthetic-fallback-model",
                    "brand": "Demo",
                    "model": "SYN-01",
                    "name": "Synthetic Model",
                    "deviceCategory": "AC",
                    "imageUrl": None,
                    "imageSourcePageUrl": None,
                    "imageVerificationStatus": "CATEGORY_FALLBACK",
                    "imageUsageRights": "ORIGINAL_PROJECT_ASSET",
                    "provenance": {
                        "factOrigin": "SYNTHETIC_DEMO",
                        "sourceUrl": None,
                        "collectedAtUtc": "2026-12-15T11:20:00Z",
                    },
                },
            ],
        }
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            snap_path = Path(td) / "catalog-snapshot.json"
            biz_path.write_text(json.dumps(biz), encoding="utf-8")
            snap_path.write_text(json.dumps(snap), encoding="utf-8")

            self.assertEqual(
                load_verified_catalog_image_urls(snap_path),
                {"ac-daikin-ftkz25vvmv": verified_url},
            )

            media_dir = Path(td) / "media"
            media_dir.mkdir()
            png_1x1 = (
                b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
                b"\x08\x06\x00\x00\x00\x1f\x15c4\x00\x00\x00\rIDATx\x9cc`\x00\x00"
                b"\x00\x02\x00\x01H\xaf\xa4q\x00\x00\x00\x00IEND\xaeB`\x82"
            )
            (media_dir / "demo-ac.png").write_bytes(png_1x1)
            (media_dir / "demo-other.png").write_bytes(png_1x1)
            res1 = provision_demo(
                biz_path,
                media_dir,
                cfg,
                None,
                client=fake,
                catalog_snapshot_path=snap_path,
            )
            # Only the 1 service offering uploaded media; BOTH products skipped Storage upload
            self.assertEqual(len(fake.upload_calls), 1)
            self.assertEqual(res1["persistedCounts"]["productsWithDirectImageUrl"], 1)
            self.assertEqual(res1["persistedCounts"]["productsWithCategoryFallback"], 1)
            self.assertEqual(res1["persistedCounts"]["productStorageUploadsAvoided"], 2)

            created_prods = list(fake.products.values())[0]
            by_sku = {p["sku"]: p for p in created_prods}
            self.assertEqual(by_sku["DEMO-PRT-001"].get("imageUrl"), verified_url)
            self.assertIsNone(by_sku["DEMO-PRT-001"].get("imageMediaId"))
            self.assertIsNone(by_sku["DEMO-PRT-002"].get("imageUrl"))
            self.assertIsNone(by_sku["DEMO-PRT-002"].get("imageMediaId"))

            # Re-run must be idempotent: zero redundant PATCH /api/v1/products/{id}
            patch_count_before = sum(
                1 for m, p in fake.calls if m == "PATCH" and p.startswith("/api/v1/products/") and not p.endswith("/inventory")
            )
            res2 = provision_demo(
                biz_path,
                API_ROOT / "seed" / "media",
                cfg,
                res1,
                client=fake,
                catalog_snapshot_path=snap_path,
            )
            patch_count_after = sum(
                1 for m, p in fake.calls if m == "PATCH" and p.startswith("/api/v1/products/") and not p.endswith("/inventory")
            )
            self.assertEqual(patch_count_before, patch_count_after)
            self.assertEqual(res2["persistedCounts"]["productsUpdatedDirectUrlThisRun"], 0)

    def test_existing_product_with_attached_media_is_preserved_and_unattached_is_updated(self) -> None:
        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        verified_url = "https://www.lg.com/content/dam/channel/wcms/vn/images/may-giat/fb1209s5w_abwpevn_eavh_vn_c/new-gallery/450.jpg"
        biz = _minimal_business_fixture()
        biz["products"][0]["catalogModelKey"] = "washer-lg-fb1209s5w"
        biz["products"].append(
            {
                **biz["products"][0],
                "key": "prod_unattached",
                "sku": "DEMO-PRT-002",
                "name": "LG FB1209S5W chưa gắn media",
                "catalogModelKey": "washer-lg-fb1209s5w",
            }
        )
        snap = {
            "datasetVersion": "2.1.0",
            "collectedAtUtc": "2026-12-15T11:20:00Z",
            "models": [
                {
                    "key": "washer-lg-fb1209s5w",
                    "brand": "LG",
                    "model": "FB1209S5W",
                    "name": "LG FB1209S5W",
                    "deviceCategory": "WASHER",
                    "imageUrl": verified_url,
                    "imageSourcePageUrl": "https://www.lg.com/vn/giat-say/may-giat-long-ngang/fb1209s5w/",
                    "imageVerificationStatus": "VERIFIED_EXACT_MODEL",
                    "imageUsageRights": "OFFICIAL_MANUFACTURER_PUBLIC_CATALOG",
                    "provenance": {
                        "factOrigin": "VERIFIED_PUBLIC_CATALOG",
                        "sourceUrl": "https://www.lg.com/vn/giat-say/may-giat-long-ngang/fb1209s5w/",
                        "collectedAtUtc": "2026-12-15T11:20:00Z",
                    },
                }
            ],
        }
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            snap_path = Path(td) / "catalog-snapshot.json"
            biz_path.write_text(json.dumps(biz), encoding="utf-8")
            snap_path.write_text(json.dumps(snap), encoding="utf-8")

            first = provision_demo(biz_path, API_ROOT / "seed" / "media", cfg, None, client=fake)
            org_id = first["organizations"]["org1"]["id"]
            for p in fake.products[org_id]:
                if p["sku"] == "DEMO-PRT-001":
                    p["imageMediaId"] = "media-v1-owned"
                    p["imageUrl"] = "https://supabase.example.test/storage/v1/object/public/v1.png"

            second = provision_demo(
                biz_path,
                API_ROOT / "seed" / "media",
                cfg,
                first,
                client=fake,
                catalog_snapshot_path=snap_path,
            )
            by_sku = {p["sku"]: p for p in fake.products[org_id]}
            self.assertEqual(by_sku["DEMO-PRT-001"]["imageMediaId"], "media-v1-owned")
            self.assertEqual(
                by_sku["DEMO-PRT-001"]["imageUrl"],
                "https://supabase.example.test/storage/v1/object/public/v1.png",
            )
            self.assertEqual(by_sku["DEMO-PRT-002"]["imageUrl"], verified_url)
            self.assertIsNone(by_sku["DEMO-PRT-002"].get("imageMediaId"))
            self.assertEqual(second["persistedCounts"]["productsPreservedAttachedMedia"], 1)
            self.assertEqual(second["persistedCounts"]["productsUpdatedDirectUrlThisRun"], 1)

    def test_invalid_external_image_urls_are_rejected(self) -> None:
        from validate_catalog import validate_external_image_url

        self.assertEqual(
            validate_external_image_url("https://www.daikin.com.vn/media/catalog/product/a.png"),
            [],
        )
        self.assertTrue(validate_external_image_url("http://example.com/a.png"))
        self.assertTrue(validate_external_image_url("https://localhost/a.png"))
        self.assertTrue(validate_external_image_url("https://127.0.0.1/a.png"))
        self.assertTrue(validate_external_image_url("https://192.168.1.50/a.png"))
        self.assertTrue(validate_external_image_url("https://10.0.0.1/a.png"))
        self.assertTrue(validate_external_image_url("https://example.com/" + "a" * 250 + ".png"))
        self.assertTrue(
            validate_external_image_url("https://cdn.example.com/a.jpg?X-Amz-Signature=abc123&X-Amz-Expires=300")
        )
        self.assertTrue(validate_external_image_url("https://googleads.g.doubleclick.net/pixel.gif"))

    def test_part_image_ref_and_metrics_and_ssrf_live_guard(self) -> None:
        from seed_dev import load_verified_catalog_bundle
        from validate_catalog import verify_external_image_url_live

        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        part_url = "https://karofi.karofi.com/karofi-com/2025/11/bo-loi-loc-tho-karofi-123.png"
        biz = _minimal_business_fixture()
        biz["products"][0].pop("catalogModelKey", None)
        biz["products"][0]["imageRef"] = "part-wp-pre-123-karofi"
        snap = {
            "datasetVersion": "2.1.0",
            "collectedAtUtc": "2026-12-15T11:50:00Z",
            "models": [
                {
                    "key": "wp-karofi-ero80",
                    "brand": "Karofi",
                    "model": "ERO80",
                    "name": "Karofi ERO80",
                    "deviceCategory": "WATER_PURIFIER",
                    "manufacturerWarrantyMonths": 24,
                    "specs": {"filtrationStages": 8},
                    "provenance": {
                        "factOrigin": "VERIFIED_PUBLIC_CATALOG",
                        "sourceUrl": "https://karofi.com/en/water-purifier-karofi-ero-ero80.html",
                        "collectedAtUtc": "2026-12-15T11:50:00Z",
                    },
                }
            ],
            "partImages": {
                "part-wp-pre-123-karofi": {
                    "imageUrl": part_url,
                    "imageSourcePageUrl": "https://karofi.com/bo-loi-loc-tho-karofi-1-2-3.html",
                    "imageVerificationStatus": "VERIFIED_EXACT_MODEL",
                    "imageUsageRights": "OFFICIAL_MANUFACTURER_PUBLIC_CATALOG",
                    "collectedAtUtc": "2026-12-15T11:50:00Z",
                }
            },
        }
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            snap_path = Path(td) / "catalog-snapshot.json"
            biz_path.write_text(json.dumps(biz), encoding="utf-8")
            snap_path.write_text(json.dumps(snap), encoding="utf-8")
            _, part_urls, _ = load_verified_catalog_bundle(snap_path)
            self.assertEqual(part_urls["part-wp-pre-123-karofi"], part_url)

            res = provision_demo(
                biz_path, API_ROOT / "seed" / "media", cfg, None, client=fake, catalog_snapshot_path=snap_path
            )
            created_prod = list(fake.products.values())[0][0]
            self.assertEqual(created_prod.get("imageUrl"), part_url)
            self.assertIsNone(created_prod.get("imageMediaId"))
            self.assertEqual(res["persistedCounts"]["productsWithDirectImageUrl"], 1)
            self.assertEqual(res["persistedCounts"]["imageCoveragePct"], 100.0)
            self.assertIn("elapsedSeconds", res["persistedCounts"])

        ok_local, _ = verify_external_image_url_live("https://127.0.0.1/test.png")
        self.assertFalse(ok_local)

    def test_cod_delivered_paid_triggers_product_review_and_admin_resync(self) -> None:
        from demo_journeys import run_journeys

        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        seed = {
            "datasetVersion": "2.1.0",
            "targetBinding": cfg.binding(),
            "identities": {
                "demoAdmin": {"key": "demoAdmin", "role": "ADMIN"},
                "owner_orgSgAc": {"key": "owner_orgSgAc", "role": "ORGANIZATION"},
                "cust_03": {"key": "cust_03", "role": "CUSTOMER"},
            },
            "organizations": {"orgSgAc": {"id": "org-sg-ac"}},
            "serviceOfferings": {},
            "products": {
                "prod_1": {
                    "id": "prod-1",
                    "sku": "DEMO-PRT-001",
                    "orgKey": "orgSgAc",
                    "installable": False,
                }
            },
            "devices": {},
        }
        fake.orders["ord-cancel"] = {"id": "ord-cancel", "status": "CANCELLED"}
        fake.orders["ord-vnp"] = {"id": "ord-vnp", "status": "AWAITING_PAYMENT"}
        fake.orders["ord-deliv"] = {
            "id": "ord-deliv",
            "status": "DELIVERED",
            "paymentStatus": "PAID",
            "lines": [{"id": "line-1", "productId": "prod-1"}],
        }
        fake.returns["ord-deliv"] = [{"id": "ret-1", "refundStatus": "REFUNDED"}]
        res = run_journeys(
            {
                **seed,
                "identities": {
                    **seed["identities"],
                    **{f"cust_{i:02d}": {"key": f"cust_{i:02d}", "role": "CUSTOMER"} for i in range(1, 14)},
                    "orgAdmin_orgSgAc": {"key": "orgAdmin_orgSgAc", "role": "ORGANIZATION"},
                },
            },
            cfg,
            {
                "targetBinding": cfg.binding(),
                "journeys": {
                    "cod_cancel_01": {"orderId": "ord-cancel"},
                    "cod_cancel_02": {"orderId": "ord-cancel"},
                    "cod_delivered_01": {
                        "type": "COD_DELIVERED_PAID",
                        "orderId": "ord-deliv",
                        "status": "DELIVERED",
                        "paymentStatus": "PAID",
                    },
                    **{f"cod_delivered_{i:02d}": {"orderId": "ord-deliv"} for i in range(2, 7)},
                    "cod_failed_resellable": {"orderId": "ord-cancel"},
                    "cod_failed_damaged": {"orderId": "ord-cancel"},
                    "cod_partial_return_admin_takeover": {"orderId": "ord-deliv", "returnId": "ret-1"},
                    "vnpay_sandbox_url_01": {"orderId": "ord-vnp"},
                },
            },
            client=fake,
        )
        # Note: fake.orders["ord-1"] has DELIVERED, so cod_delivered_01 is reused and triggers review_prod_01!
        self.assertIn("review_prod_01", res["journeys"])
        self.assertEqual(res["journeys"]["review_prod_01"]["type"], "PRODUCT_REVIEW")
        self.assertTrue(
            any(m == "POST" and p == "/api/v1/admin/service-reviews/resync-product-rating" for m, p in fake.calls)
        )

    def test_provision_submits_and_verifies_org_credentials_when_required(self) -> None:
        from seed_dev import provision_demo

        cfg = self._test_cfg()
        fake = FakeGatewayClient()
        fake.credential_types = [
            {
                "id": "ct-1",
                "code": "REFRIGERATION_LICENSE",
                "defaultTargetScope": "ORGANIZATION",
                "defaultRequiresExpiry": True,
                "active": True,
            }
        ]
        biz = _minimal_business_fixture()
        biz["targetBinding"] = cfg.binding()
        with tempfile.TemporaryDirectory() as td:
            biz_path = Path(td) / "biz.json"
            biz_path.write_text(json.dumps(biz), encoding="utf-8")
            provision_demo(biz_path, API_ROOT / "seed" / "media", cfg, None, client=fake)
        self.assertTrue(
            any(m == "POST" and p == "/api/v1/providers/current/credentials/ct-1" for m, p in fake.calls)
        )
        self.assertTrue(
            any(m == "POST" and p.startswith("/api/v1/admin/credentials/") and p.endswith("/verify") for m, p in fake.calls)
        )
        org_creds = list(fake.org_credentials.values())[0]
        self.assertEqual(org_creds[0]["status"], "VERIFIED")

    def test_duplicate_model_image_url_rejected_by_validator(self) -> None:
        from validate_catalog import validate_catalog_snapshot

        ac_sha = "0" * 64
        dup_url = "https://example.com/shared-ac.jpg"
        snap = {
            "schemaVersion": "1.0.0",
            "datasetVersion": "2.1.0",
            "collectedAtUtc": "2026-12-15T00:00:00Z",
            "models": [
                {
                    "key": "ac-a",
                    "brand": "Daikin",
                    "model": "A1",
                    "name": "AC A",
                    "deviceCategory": "AC",
                    "specs": {},
                    "provenance": {"factOrigin": "VERIFIED_PUBLIC_CATALOG", "sourceUrl": "https://example.com/a", "collectedAtUtc": "2026-12-15T00:00:00Z"},
                    "images": [{"localPath": "media/demo-ac.png", "sha256": ac_sha, "mimeType": "image/png", "sizeBytes": 560, "usageRights": "ORIGINAL_PROJECT_ASSET", "verificationStatus": "CATEGORY_FALLBACK"}],
                    "imageUrl": dup_url,
                    "imageSourcePageUrl": "https://example.com/a",
                    "imageVerificationStatus": "VERIFIED_EXACT_MODEL",
                    "imageUsageRights": "MANUFACTURER_PERMITTED",
                },
                {
                    "key": "ac-b",
                    "brand": "Panasonic",
                    "model": "B1",
                    "name": "AC B",
                    "deviceCategory": "AC",
                    "specs": {},
                    "provenance": {"factOrigin": "VERIFIED_PUBLIC_CATALOG", "sourceUrl": "https://example.com/b", "collectedAtUtc": "2026-12-15T00:00:00Z"},
                    "images": [{"localPath": "media/demo-ac.png", "sha256": ac_sha, "mimeType": "image/png", "sizeBytes": 560, "usageRights": "ORIGINAL_PROJECT_ASSET", "verificationStatus": "CATEGORY_FALLBACK"}],
                    "imageUrl": dup_url,
                    "imageSourcePageUrl": "https://example.com/b",
                    "imageVerificationStatus": "VERIFIED_EXACT_MODEL",
                    "imageUsageRights": "MANUFACTURER_PERMITTED",
                },
            ],
        }
        errors = validate_catalog_snapshot(snap)
        self.assertTrue(any("duplicate external imageUrl" in err for err in errors), errors)

    def test_image_verification_tiers_and_category_fallback_handling(self) -> None:
        from seed_dev import load_verified_catalog_bundle
        from validate_catalog import validate_catalog_snapshot

        washer_sha = "0" * 64
        ac_sha = "1" * 64
        snap = {
            "schemaVersion": "1.0.0",
            "datasetVersion": "2.1.0",
            "collectedAtUtc": "2026-12-15T00:00:00Z",
            "models": [
                {
                    "key": "washer-rep",
                    "brand": "Toshiba",
                    "model": "TW-BK95G4VWW",
                    "name": "Washer Rep",
                    "deviceCategory": "WASHER",
                    "specs": {},
                    "provenance": {"factOrigin": "VERIFIED_PUBLIC_CATALOG", "sourceUrl": "https://example.com/w1", "collectedAtUtc": "2026-12-15T00:00:00Z"},
                    "images": [{"localPath": "media/demo-washer.png", "sha256": washer_sha, "mimeType": "image/png", "sizeBytes": 560, "usageRights": "ORIGINAL_PROJECT_ASSET", "verificationStatus": "CATEGORY_FALLBACK"}],
                    "imageUrl": "https://example.com/washer-rep.png",
                    "imageSourcePageUrl": "https://example.com/w1",
                    "imageVerificationStatus": "VERIFIED_REPRESENTATIVE",
                    "imageUsageRights": "MANUFACTURER_PERMITTED",
                },
                {
                    "key": "ac-fallback",
                    "brand": "Daikin",
                    "model": "FB-1",
                    "name": "AC Fallback",
                    "deviceCategory": "AC",
                    "specs": {},
                    "provenance": {"factOrigin": "VERIFIED_PUBLIC_CATALOG", "sourceUrl": "https://example.com/ac1", "collectedAtUtc": "2026-12-15T00:00:00Z"},
                    "images": [{"localPath": "media/demo-ac.png", "sha256": ac_sha, "mimeType": "image/png", "sizeBytes": 560, "usageRights": "ORIGINAL_PROJECT_ASSET", "verificationStatus": "CATEGORY_FALLBACK"}],
                    "imageUrl": None,
                    "imageSourcePageUrl": None,
                    "imageVerificationStatus": "CATEGORY_FALLBACK",
                    "imageUsageRights": "ORIGINAL_PROJECT_ASSET",
                },
            ],
            "partImages": {
                "part-exact": {
                    "imageUrl": "https://example.com/part-exact.jpg",
                    "imageSourcePageUrl": "https://example.com/p1",
                    "imageVerificationStatus": "VERIFIED_EXACT_PART",
                    "imageUsageRights": "MANUFACTURER_PERMITTED",
                    "collectedAtUtc": "2026-12-15T00:00:00Z",
                },
                "part-illus": {
                    "imageUrl": "https://example.com/part-illus.png",
                    "imageSourcePageUrl": "https://commons.wikimedia.org/wiki/File:Test.png",
                    "imageVerificationStatus": "CATEGORY_ILLUSTRATION",
                    "imageUsageRights": "LICENSED_STOCK",
                    "collectedAtUtc": "2026-12-15T00:00:00Z",
                },
            },
        }
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            snap_path = root / "catalog-snapshot.json"
            snap_path.write_text(json.dumps(snap), encoding="utf-8")
            errors = validate_catalog_snapshot(snap)
            self.assertEqual(errors, [])
            model_urls, part_urls, _ = load_verified_catalog_bundle(snap_path)
            self.assertEqual(model_urls, {"washer-rep": "https://example.com/washer-rep.png"})
            self.assertEqual(
                part_urls,
                {
                    "part-exact": "https://example.com/part-exact.jpg",
                    "part-illus": "https://example.com/part-illus.png",
                },
            )


if __name__ == "__main__":
    unittest.main()
