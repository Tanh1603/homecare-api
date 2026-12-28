"""Offline checks only. No gateway, seed, database or payment calls."""
import copy
import csv
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT.parent / "e2e/scripts"))
from demo_journeys import ac_for_customer  # noqa: E402
from validate_catalog import validate_business_seed  # noqa: E402


class DemoContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.biz = json.loads((ROOT / "fixtures/demo-business-seed.json").read_text(encoding="utf-8"))
        cls.snap = json.loads((ROOT / "catalog/catalog-snapshot.json").read_text(encoding="utf-8"))

    def reject(self, group, changes, expected, index=0):
        data = copy.deepcopy(self.biz)
        data[group][index].update(changes)
        errors = validate_business_seed(data, self.snap, set(), set())
        self.assertTrue(any(expected in error for error in errors), errors)

    def test_appliance_is_not_its_own_spare_part(self):
        model = self.biz["products"][0]["catalogModelKey"]
        self.reject("products", {"compatibleModelKeys": [model]}, "appliance used")

    def test_verified_filter_requires_evidence(self):
        idx = next(i for i, p in enumerate(self.biz["products"]) if p["sku"] == "DEMO-PRT-089")
        self.reject("products", {"compatibilitySourceUrl": ""}, "HTTPS source", idx)
        self.reject("products", {"compatibleModelKeys": []}, "requires model", idx)

    def test_service_shape(self):
        self.reject("serviceOfferings", {"imageRef": "PLUMBING"}, "service image")
        self.reject("serviceOfferings", {"orgKey": "orgSgWater"}, "technician skill")
        self.reject("serviceOfferings", {"partImageRef": "missing"}, "unknown part image")

    def test_household_ownership(self):
        self.reject("households", {"ownerKey": "demoAdmin"}, "ownerKey")
        self.reject("households", {"key": self.biz["households"][1]["key"]}, "household key")

    def test_device_selection(self):
        devices = {d["key"]: dict(d, ownerKey=h["ownerKey"])
                   for h in self.biz["households"] for d in h["devices"]}
        self.assertIsNone(ac_for_customer(devices, "cust_02"))
        self.assertEqual(ac_for_customer(devices, "cust_08")["ownerKey"], "cust_08")
        self.assertEqual(ac_for_customer(devices, "cust_08")["deviceType"], "AC")
        self.assertEqual(ac_for_customer(devices, "cust_01")["deviceType"], "AC")

    def test_journey_matrix(self):
        with (ROOT / "fixtures/demo-journeys.csv").open(encoding="utf-8", newline="") as source:
            rows = list(csv.DictReader(source))
        self.assertEqual([r["journey"] for r in rows], [f"J{i:02d}" for i in range(1, 21)])
        customers = {x["key"] for x in self.biz["identities"] if x["role"] == "CUSTOMER"}
        self.assertEqual({r["customer"] for r in rows}, customers)
        for row in rows:
            self.assertIn(row["coverage"], {"API", "TEST_ONLY", "PARTIAL", "MANUAL"})
            self.assertEqual(bool(row["manifest_key"]), row["coverage"] != "MANUAL")
            self.assertTrue(row["required_evidence"])
