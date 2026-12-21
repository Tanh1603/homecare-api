"""Run only against the freshly provisioned, preflighted local E2E stack."""
import json
import sys
from pathlib import Path
from uuid import uuid4

from e2e_scenarios import OMIT_DEVICE, ScenarioRunner, _assert
from e2e_seed import GatewayHttpError


def run(manifest):
    data = json.loads(Path(manifest).read_text())
    gateway = "http://127.0.0.1:18080"
    _assert(data["gatewayUrl"] == gateway and data["dataset"] == "E2E_BASE_SEED", "Not TEST")
    runner = ScenarioRunner(data, gateway, "http://127.0.0.1:18090", "http://127.0.0.1:18000")
    request = runner.client.request
    used = set()
    failed = False
    for case, actor, device in [
        ("QA45", "customerA0", OMIT_DEVICE),
        ("QA46", "customerA1", OMIT_DEVICE),
        ("QA47", "customerA0", OMIT_DEVICE),
        ("QA48-a", "customerA", OMIT_DEVICE),
        ("QA48-b", "customerA", None),
        ("QA48-c", "customerA", data["devices"]["deviceAcA1"]["id"]),
    ]:
        token = runner.tokens[actor]
        try:
            if actor != "customerA":
                _assert(not list(runner._pages("/api/v1/devices", token)), "unexpected devices")
                households = list(runner._pages("/api/v1/households", token))
                _assert(len(households) == int(actor == "customerA0"), "household mismatch")
            address = runner._ensure_customer_a_address(actor)
            if case == "QA47":
                product = data["products"]["screwKitNoWarranty"]["id"]
                _assert(runner._get_product(product)["availableQty"] > 0, "stock fixture")
                body = {"items": [{"productId": product, "quantity": 1}],
                        "shippingAddress": "123 Le Loi, Q1, HCMC", "paymentMethod": "COD"}
                order = request("POST", "/api/v1/orders", token, body=body,
                                extra_headers={"Idempotency-Key": str(uuid4())})["data"]
                saved = request("GET", "/api/v1/orders/" + order["id"], token)["data"]
                line, = saved["lines"]
                _assert(saved["status"] == "CONFIRMED" and saved["paymentMethod"] == "COD"
                        and line["productId"] == product and not line.get("targetDeviceId"), "COD mismatch")
                print(case, "PASS COD confirmed after GET")
                continue
            for day in range(1, 15):
                if day in used:
                    continue
                preview = runner._fixed_payload(day, case, address, 2, device)
                fields = ("serviceId", "serviceAddressId", "preferredStart", "preferredEnd", "deviceId")
                result = request("POST", "/api/v1/bookings/availability-preview", token,
                                 body={k: preview[k] for k in fields if k in preview})["data"]
                if result["status"] == "AVAILABLE":
                    used.add(day)
                    runner._create_fixed_booking(day, case, device_id=device, actor=actor, retry=False)
                    print(case, "PASS persisted day+", day)
                    break
                if result["status"] in ("MISSING_REQUIRED_INFO", "DEPENDENCY_UNAVAILABLE"):
                    print(case, "BLOCKED", result["status"], result.get("reasonCodes"))
                    break
            else:
                print(case, "BLOCKED no available slot", result["status"], result.get("reasonCodes"))
        except GatewayHttpError as exc:
            print(case, "FAIL HTTP", exc.status, json.loads(exc.body).get("code"))
            failed = True
        except AssertionError:
            print(case, "FAIL assertion")
            failed = True
    return int(failed)


if __name__ == "__main__":
    sys.exit(run(sys.argv[1]))
