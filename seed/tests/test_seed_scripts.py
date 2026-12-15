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
    create_dev_backup,
    list_backups,
    restore_dev_backup,
    verify_backup_integrity,
)
from e2e_seed import GatewayHttpError  # noqa: E402
from seed_dev import (  # noqa: E402
    DevAuthBlockedError,
    TargetConfig,
    provision_demo,
    validate_manifest_binding,
    validate_target_config,
)
from validate_catalog import validate_catalog_snapshot  # noqa: E402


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
        self._seq = 0

    def _next_id(self, prefix: str) -> str:
        self._seq += 1
        return f"{prefix}-{self._seq:04d}"

    def mint_token(self, identity: dict[str, Any]) -> tuple[str, str]:
        return f"sub-{identity['key']}", f"tok-{identity['key']}"

    def upload_public_image(self, token: str, org_id: str, png_path: Path) -> str:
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
            return {"data": {"items": self.techs.get(org_id or "", [])}}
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
            stale_manifest = {
                "targetBinding": cfg.binding(),
                "uploadedMedia": {"prod:DEMO-PRT-001": "media-stale"},
                "products": {},
            }
            res = provision_demo(
                biz_path, API_ROOT / "seed" / "media", cfg, stale_manifest, client=fake
            )
            self.assertNotEqual(res["uploadedMedia"]["prod:DEMO-PRT-001"], "media-stale")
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


if __name__ == "__main__":
    unittest.main()
