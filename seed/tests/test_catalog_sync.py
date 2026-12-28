import json
import sys
import unittest
from pathlib import Path

SEED = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SEED / "scripts"))
from validate_catalog import validate_business_seed, validate_catalog_snapshot  # noqa: E402


class CatalogSyncTest(unittest.TestCase):
    def setUp(self):
        self.catalog = json.loads((SEED / "catalog/catalog-snapshot.json").read_text("utf-8"))
        self.biz = json.loads((SEED / "fixtures/demo-business-seed.json").read_text("utf-8"))

    def errors(self):
        return "\n".join(validate_business_seed(self.biz, self.catalog, set(), set()))

    def test_fixture(self):
        self.assertEqual(self.errors(), "")
        offered = {p.get("catalogModelKey") for p in self.biz["products"]}
        for model in self.catalog["models"]:
            if model.get("imageUrl"):
                self.assertIn(model["key"], offered)

    def test_counts(self):
        self.catalog["verifiedCount"] += 1
        self.assertIn("verifiedCount", str(validate_catalog_snapshot(self.catalog)))

    def test_fee_policy(self):
        offer = next(x for x in self.biz["serviceOfferings"] if x["inspectionFee"])
        offer["inspectionFeePolicy"] = "NO_FEE"
        self.assertIn("inspectionFeePolicy", self.errors())

    def test_template_price_drift(self):
        self.biz["serviceOfferings"][0]["basePrice"] += 1
        self.assertIn("basePrice", self.errors())

    def test_unrelated_part(self):
        part = next(p for p in self.biz["products"] if p["productType"] == "SMALL_PART")
        part["compatibleModelKeys"] = [next(m["key"] for m in self.catalog["models"]
                                             if m["deviceCategory"] != part["category"])]
        self.assertIn("compatibleModelKeys", self.errors())

    def test_no_cleaning_as_installation(self):
        product = next(p for p in self.biz["products"] if p["installable"] and p["category"] == "WASHER")
        product["installationServiceRef"] = next(o["serviceRef"] for o in self.biz["serviceOfferings"]
            if o["orgKey"] == product["orgKey"] and o["name"].startswith("Vệ sinh tháo lồng"))
        self.assertIn("installationServiceRef", self.errors())

    def test_wrong_merchant(self):
        product = next(p for p in self.biz["products"] if p["installable"])
        product["orgKey"] = "orgDnMulti"
        self.assertIn("installationServiceRef", self.errors())
