"""Offline request serialization checks. No Gateway, tokens or live fixtures."""
import io
import json
import unittest
from unittest.mock import Mock, patch
from uuid import uuid4

from e2e_scenarios import E2EClient, GatewayHttpError, OMIT_DEVICE, ScenarioRunner


class BookingContracts(unittest.TestCase):
    def setUp(self):
        self.runner = ScenarioRunner.__new__(ScenarioRunner)
        self.runner.tokens = {"customerA": "A", "customerB": "B"}
        self.runner.client = E2EClient("http://127.0.0.1:18080", "http://127.0.0.1:18090")
        self.runner._ensure_customer_a_address = Mock(return_value=str(uuid4()))
        self.runner.resolved = {"serviceOfferings": {"acCleaningFixed": {"id": str(uuid4())}}}

    def test_qa48_wire(self):
        keys = set()
        slots = set()
        for day, value in enumerate((OMIT_DEVICE, None, str(uuid4())), 1):
            posts = []
            saved = {"id": str(uuid4())}
            if value is not OMIT_DEVICE:
                saved["deviceId"] = value

            def respond(request, **kwargs):
                if request.method == "POST":
                    self.assertEqual(request.full_url, "http://127.0.0.1:18080/api/v1/bookings")
                    posts.append(json.loads(request.data))
                else:
                    self.assertEqual(request.method, "GET")
                    self.assertTrue(request.full_url.endswith("/bookings/" + saved["id"]))
                return io.BytesIO(json.dumps({"data": saved}).encode())

            with patch("urllib.request.urlopen", side_effect=respond) as transport:
                self.runner._create_fixed_booking(day, "qa48", device_id=value)
                self.assertEqual(transport.call_count, 3)
            self.assertEqual(len(posts), 2)
            self.assertEqual(*posts)
            self.assertEqual(posts[0].get("deviceId", OMIT_DEVICE), value)
            keys.add(posts[0]["clientRequestId"])
            slots.add(posts[0]["preferredStart"])
        self.assertEqual((len(keys), len(slots)), (3, 3))

    def test_qa56_owner_and_foreign_history(self):
        booking, device = str(uuid4()), str(uuid4())
        state = {"data": {"status": "ACCEPTED", "deviceId": None, "version": 1}}
        history = {"data": {"items": []}}
        path = "/api/v1/bookings/" + booking
        client = self.runner.client
        client.request = Mock(side_effect=[
            state, history, GatewayHttpError(409, path, "DEVICE_REFERENCE_INVALID"), state, history
        ])
        self.runner.check_qa56(booking, device)
        calls = client.request.call_args_list
        self.assertEqual(calls[2].args, ("POST", path + "/link-device", "A"))
        self.assertEqual(calls[2].kwargs["body"], {"deviceId": device})
        for index in (1, 4):
            self.assertEqual(calls[index].args, ("GET", f"/api/v1/devices/{device}/care-history?page=1&size=50", "B"))
