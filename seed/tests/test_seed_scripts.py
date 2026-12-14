"""Regression tests for HomeCare seed validation, target/manifest guards, idempotency, and crash recovery.

Uses stdlib unittest only (zero external dependencies). Run with:
  python -m unittest discover -s seed/tests -v
"""

from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

API_ROOT = Path(__file__).resolve().parents[2]
SEED_SCRIPTS = API_ROOT / "seed" / "scripts"
E2E_SCRIPTS = API_ROOT / "e2e" / "scripts"
for p in (SEED_SCRIPTS, E2E_SCRIPTS):
    if str(p) not in sys.path:
        sys.path.insert(0, str(p))

from demo_journeys import run_journeys  # noqa: E402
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

            recovered = provision_demo(biz_path, media_dir, cfg, None, client=fake)
            self.assertEqual(
                recovered["persistedCounts"]["publishedActiveOfferings"], 1
            )
            self.assertEqual(
                recovered["persistedCounts"]["recoveredInventoryProductsThisRun"], 1
            )
            self.assertEqual(recovered["products"]["prod_1"]["availableQty"], 50)
            self.assertEqual(len(fake.warranties["dev-pre"]), 1)
            self.assertEqual(len(fake.maint_schedules["dev-pre"]), 1)
            self.assertEqual(len(fake.care_history["dev-pre"]), 1)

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


if __name__ == "__main__":
    unittest.main()
