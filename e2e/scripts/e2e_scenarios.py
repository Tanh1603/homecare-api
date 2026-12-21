#!/usr/bin/env python3
"""Real live Gateway business E2E scenario runner for HomeCare.

Executes authenticated end-to-end business scenarios against the running
homecare-e2e Docker stack (Gateway, microservices, PostgreSQL, RabbitMQ,
Redis, e2e-jwks, ai-api). Never uses mocks or Testcontainers.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

from e2e_seed import E2EClient, GatewayHttpError, _items


def _assert(cond: bool, msg: str) -> None:
    if not cond:
        raise AssertionError(msg)


def _expect_status(fn, allowed: set[int], label: str) -> int:
    try:
        fn()
    except GatewayHttpError as exc:
        if exc.status in allowed:
            return exc.status
        raise AssertionError(
            f"{label}: expected HTTP {allowed}, got {exc.status}: {exc.body[:250]}"
        ) from None
    raise AssertionError(
        f"{label}: expected HTTP {allowed}, but request succeeded (2xx)"
    )


DEFAULT_DEVICE = object()
OMIT_DEVICE = object()


class ScenarioRunner:
    def __init__(
        self, resolved: dict[str, Any], gateway_url: str, jwks_url: str, ai_url: str
    ) -> None:
        self.resolved = resolved
        self.gateway_url = gateway_url.rstrip("/")
        self.ai_url = ai_url.rstrip("/")
        self.client = E2EClient(gateway_url, jwks_url)
        self.tokens: dict[str, str] = {}
        for key, ident in resolved["identities"].items():
            _, tok = self.client.mint_token(ident)
            self.tokens[key] = tok
        self.results: list[dict[str, Any]] = []

    def run_case(self, suite: str, name: str, fn) -> None:
        t0 = time.monotonic()
        try:
            detail = fn() or "ok"
            self.results.append(
                {
                    "suite": suite,
                    "scenario": name,
                    "status": "PASS",
                    "durationMs": int((time.monotonic() - t0) * 1000),
                    "detail": detail,
                }
            )
        except Exception as exc:  # noqa: BLE001
            self.results.append(
                {
                    "suite": suite,
                    "scenario": name,
                    "status": "FAIL",
                    "durationMs": int((time.monotonic() - t0) * 1000),
                    "detail": f"{type(exc).__name__}: {exc}",
                }
            )

    # ------------------------------------------------------------------
    # 1. Security & RBAC
    # ------------------------------------------------------------------
    def suite_security(self) -> None:
        self.run_case(
            "security", "unauthenticated_rejected_401", self._sec_unauthenticated
        )
        self.run_case("security", "suspended_user_rejected", self._sec_suspended_user)
        self.run_case(
            "security",
            "cross_customer_device_isolation",
            self._sec_cross_customer_device,
        )
        self.run_case(
            "security", "cross_tenant_org_product_isolation", self._sec_cross_tenant_org
        )
        self.run_case(
            "security",
            "non_admin_blocked_from_admin_endpoints",
            self._sec_non_admin_blocked,
        )

    def _sec_unauthenticated(self) -> str:
        code = _expect_status(
            lambda: self.client.request("GET", "/api/v1/households"),
            {401},
            "unauthenticated /api/v1/households",
        )
        return f"HTTP {code} enforced"

    def _sec_suspended_user(self) -> str:
        code = _expect_status(
            lambda: self.client.request(
                "GET", "/api/v1/households", self.tokens["suspendedUser"]
            ),
            {401, 403},
            "suspended user rejected",
        )
        return f"suspended JWT rejected with HTTP {code}"

    def _sec_cross_customer_device(self) -> str:
        dev_b_id = self.resolved["devices"]["deviceWasherB1"]["id"]
        code = _expect_status(
            lambda: self.client.request(
                "GET", f"/api/v1/devices/{dev_b_id}", self.tokens["customerA"]
            ),
            {403, 404},
            "customerA reading customerB device",
        )
        return f"cross-customer device read blocked with HTTP {code}"

    def _sec_cross_tenant_org(self) -> str:
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        prod_a_id = self.resolved["products"]["screwKitNoWarranty"]["id"]
        code = _expect_status(
            lambda: self.client.request(
                "PATCH",
                f"/api/v1/products/{prod_a_id}/inventory",
                self.tokens["ownerB"],
                org_id=org_a_id,
                body={"availableQty": 999},
            ),
            {403},
            "ownerB mutating orgA product",
        )
        return f"cross-tenant org mutation blocked with HTTP {code}"

    def _sec_non_admin_blocked(self) -> str:
        code = _expect_status(
            lambda: self.client.request(
                "GET", "/api/v1/admin/organizations", self.tokens["staffA"]
            ),
            {403},
            "staffA calling admin endpoint",
        )
        return f"non-admin blocked with HTTP {code}"

    # ------------------------------------------------------------------
    # 2. Household Lifecycle
    # ------------------------------------------------------------------
    def suite_household(self) -> None:
        self.run_case(
            "household",
            "seeded_device_warranty_care_maintenance_reads",
            self._hh_seeded_reads,
        )
        self.run_case(
            "household",
            "create_and_archive_disposable_device",
            self._hh_device_lifecycle,
        )

    def _hh_seeded_reads(self) -> str:
        dev_id = self.resolved["devices"]["deviceAcA1"]["id"]
        tok = self.tokens["customerA"]
        dev = self.client.request("GET", f"/api/v1/devices/{dev_id}", tok)["data"]
        _assert(dev["serialNumber"] == "E2E-SN-AC-001", "serial mismatch")
        warranties = _items(
            self.client.request("GET", f"/api/v1/devices/{dev_id}/warranties", tok)
        )
        schedules = _items(
            self.client.request(
                "GET", f"/api/v1/devices/{dev_id}/maintenance-schedules", tok
            )
        )
        care = _items(
            self.client.request("GET", f"/api/v1/devices/{dev_id}/care-history", tok)
        )
        _assert(
            len(warranties) >= 1 and len(schedules) >= 1 and len(care) >= 1,
            "missing seeded sub-records",
        )
        return f"device={dev_id} warranties={len(warranties)} schedules={len(schedules)} care={len(care)}"

    def _hh_device_lifecycle(self) -> str:
        tok = self.tokens["customerA"]
        hh_id = self.resolved["households"]["householdA"]["id"]
        suffix = uuid.uuid4().hex[:8]
        created = self.client.request(
            "POST",
            "/api/v1/devices",
            tok,
            body={
                "householdId": hh_id,
                "name": f"E2E Temp Fan {suffix}",
                "deviceType": "OTHER",
                "brand": "Panasonic",
                "model": f"F-{suffix}",
                "serialNumber": f"E2E-TEMP-{suffix}",
            },
        )["data"]
        dev_id = created["id"]
        archived = self.client.request(
            "POST", f"/api/v1/devices/{dev_id}/archive", tok
        )["data"]
        _assert(
            archived.get("status") == "ARCHIVED",
            f"expected ARCHIVED, got {archived.get('status')}",
        )
        return f"created & archived disposable device {dev_id}"

    # ------------------------------------------------------------------
    # 3. Commerce, COD, Inventory & Manual Refund
    # ------------------------------------------------------------------
    def suite_commerce(self) -> None:
        self.run_case(
            "commerce",
            "cod_idempotent_create_and_cancel_restores_stock",
            self._comm_cod_idempotent_cancel,
        )
        self.run_case(
            "commerce",
            "installable_product_blocks_cod",
            self._comm_installable_blocks_cod,
        )
        self.run_case(
            "commerce",
            "cod_dispatch_deliver_return_receive_restock_manual_refund",
            self._comm_cod_full_lifecycle,
        )
        self.run_case(
            "commerce",
            "cod_failed_delivery_resellable_and_damaged",
            self._comm_cod_failed_delivery,
        )
        self.run_case(
            "commerce",
            "manual_refund_org_admin_403_and_admin_takeover",
            self._comm_manual_refund_takeover,
        )
        self.run_case(
            "commerce",
            "vnpay_checkout_generates_sandbox_url_and_cancels",
            self._comm_vnpay_checkout,
        )

    def _get_product(self, prod_id: str) -> dict[str, Any]:
        return self.client.request("GET", f"/api/v1/products/{prod_id}")["data"]

    def _comm_cod_idempotent_cancel(self) -> str:
        prod_id = self.resolved["products"]["screwKitNoWarranty"]["id"]
        before = self._get_product(prod_id)
        before_qty = before["availableQty"]
        idem_key = f"e2e-cod-cancel-{uuid.uuid4().hex}"
        body = {
            "items": [{"productId": prod_id, "quantity": 2}],
            "shippingAddress": "123 Le Loi, Q1, HCMC",
            "paymentMethod": "COD",
        }
        o1 = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            body=body,
            extra_headers={"Idempotency-Key": idem_key},
        )["data"]
        o2 = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            body=body,
            extra_headers={"Idempotency-Key": idem_key},
        )["data"]
        _assert(o1["id"] == o2["id"], f"idempotency failed: {o1['id']} != {o2['id']}")
        _assert(
            o1["paymentMethod"] == "COD", f"expected COD, got {o1['paymentMethod']}"
        )
        _assert(
            o1["status"] == "CONFIRMED" and o1["paymentStatus"] == "UNPAID",
            "COD initial state mismatch",
        )

        mid = self._get_product(prod_id)
        _assert(
            mid["availableQty"] == before_qty - 2,
            f"expected reserved stock {before_qty - 2}, got {mid['availableQty']}",
        )

        cancelled = self.client.request(
            "POST",
            f"/api/v1/orders/{o1['id']}/cancel",
            self.tokens["customerA"],
            body={"reason": "E2E cancel before dispatch"},
        )["data"]
        _assert(
            cancelled["status"] == "CANCELLED",
            f"expected CANCELLED, got {cancelled['status']}",
        )

        after = self._get_product(prod_id)
        _assert(
            after["availableQty"] == before_qty,
            f"stock not restored: {after['availableQty']} != {before_qty}",
        )
        return f"order={o1['id']} idempotent=true stock {before_qty}->{mid['availableQty']}->{after['availableQty']}"

    def _comm_installable_blocks_cod(self) -> str:
        prod_id = self.resolved["products"]["acUnitInstallable"]["id"]
        code = _expect_status(
            lambda: self.client.request(
                "POST",
                "/api/v1/orders",
                self.tokens["customerA"],
                body={
                    "items": [{"productId": prod_id, "quantity": 1}],
                    "shippingAddress": "123 Le Loi, Q1, HCMC",
                    "installOfferingId": self.resolved["serviceOfferings"][
                        "acInstallOffering"
                    ]["id"],
                    "installConsentAccepted": True,
                    "paymentMethod": "COD",
                },
                extra_headers={
                    "Idempotency-Key": f"e2e-cod-install-{uuid.uuid4().hex}"
                },
            ),
            {400, 409, 422},
            "installable product with COD",
        )
        return f"COD with installation rejected with HTTP {code}"

    def _comm_cod_full_lifecycle(self) -> str:
        prod_id = self.resolved["products"]["acFilterWarranty"]["id"]
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        dev_a_id = self.resolved["devices"]["deviceAcA1"]["id"]
        before_qty = self._get_product(prod_id)["availableQty"]

        order = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            body={
                "items": [
                    {
                        "productId": prod_id,
                        "quantity": 1,
                        "targetDeviceId": dev_a_id,
                        "acknowledgeUnknownCompatibility": True,
                    }
                ],
                "shippingAddress": "123 Le Loi, Q1, HCMC",
                "paymentMethod": "COD",
            },
            extra_headers={"Idempotency-Key": f"e2e-cod-full-{uuid.uuid4().hex}"},
        )["data"]
        order_id = order["id"]
        line_id = order["lines"][0]["id"]

        # Dispatch
        dispatched = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/dispatch",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"note": "E2E dispatched"},
        )["data"]
        _assert(dispatched.get("dispatchedAt") is not None, "dispatchedAt not set")

        # COD deliver + collect
        delivered = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/cod-deliver",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"collectedAmount": order["totalAmount"], "note": "E2E COD collected"},
        )["data"]
        _assert(
            delivered["status"] == "DELIVERED" and delivered["paymentStatus"] == "PAID",
            "COD deliver state mismatch",
        )
        _assert(
            delivered["codCollectedAmount"] == order["totalAmount"],
            "COD collected amount mismatch",
        )
        after_deliver_qty = self._get_product(prod_id)["availableQty"]
        _assert(
            after_deliver_qty == before_qty - 1,
            f"stock mismatch after deliver: {after_deliver_qty}",
        )

        # Customer requests return
        ret = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/lines/{line_id}/returns",
            self.tokens["customerA"],
            body={"returnType": "REFUND", "quantity": 1, "reason": "E2E return test"},
        )["data"]
        return_id = ret["id"]

        # Approve (MUST NOT restock yet!)
        approved = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/returns/{return_id}/resolve",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"action": "APPROVE", "resolutionNote": "E2E approved"},
        )["data"]
        _assert(
            approved["status"] == "APPROVED",
            f"expected APPROVED, got {approved['status']}",
        )
        _assert(
            self._get_product(prod_id)["availableQty"] == after_deliver_qty,
            "stock restocked prematurely on APPROVE!",
        )

        # Physical receipt (RESELLABLE -> restocks +1!)
        received = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/returns/{return_id}/receive",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"condition": "RESELLABLE", "inspectionNote": "E2E unopened box"},
        )["data"]
        _assert(received.get("receivedAt") is not None, "receivedAt missing")
        after_receive_qty = self._get_product(prod_id)["availableQty"]
        _assert(
            after_receive_qty == before_qty,
            f"stock not restocked on receive: {after_receive_qty} != {before_qty}",
        )

        # Claim manual refund
        claimed = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/returns/{return_id}/claim-manual-refund",
            self.tokens["ownerA"],
            org_id=org_a_id,
        )["data"]
        _assert(
            claimed["refundStatus"] == "PROCESSING_MANUAL",
            f"expected PROCESSING_MANUAL, got {claimed['refundStatus']}",
        )
        claim_ver = claimed.get("claimVersion", 1)
        # Re-read committed return version for ETag/If-Match fencing
        committed_returns = _items(
            self.client.request(
                "GET",
                f"/api/v1/orders/{order_id}/returns",
                self.tokens["ownerA"],
                org_id=org_a_id,
            )
        )
        committed_ret = next(r for r in committed_returns if r["id"] == return_id)
        entity_ver = committed_ret["version"]

        # Upload real PRIVATE_EVIDENCE proof via media-service local fallback
        png_bytes = bytes.fromhex(
            "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
            "0000000a49444154789c63000100000500010d0a2db40000000049454e44ae426082"
        )
        init_up = self.client.request(
            "POST",
            "/api/v1/media/uploads/init",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={
                "purpose": "PRIVATE_EVIDENCE",
                "fileName": "e2e-refund-proof.png",
                "contentType": "image/png",
                "expectedSizeBytes": len(png_bytes),
                "organizationId": org_a_id,
            },
        )["data"]
        proof_media_id = init_up["mediaId"]
        upload_url = init_up["uploadUrl"]
        if upload_url.startswith("/"):
            upload_url = f"{self.gateway_url}{upload_url}"
        put_req = urllib.request.Request(
            upload_url,
            data=png_bytes,
            headers={
                "Content-Type": "image/png",
                "Authorization": f"Bearer {self.tokens['ownerA']}",
            },
            method="PUT",
        )
        with urllib.request.urlopen(put_req, timeout=15) as put_resp:
            _assert(
                200 <= put_resp.status < 300, f"media PUT failed: {put_resp.status}"
            )
        self.client.request(
            "POST",
            f"/api/v1/media/uploads/{proof_media_id}/confirm",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={},
        )
        # Verify cross-customer cannot access PRIVATE_EVIDENCE
        _expect_status(
            lambda: self.client.request(
                "GET",
                f"/api/v1/media/{proof_media_id}/access-url",
                self.tokens["customerB"],
            ),
            {403, 404},
            "customerB reading PRIVATE_EVIDENCE",
        )

        # Confirm manual refund with version fencing + proof
        confirmed = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/returns/{return_id}/confirm-manual-refund",
            self.tokens["ownerA"],
            org_id=org_a_id,
            extra_headers={"If-Match": f'"v{entity_ver}"'},
            body={
                "reference": f"E2E-BANK-{uuid.uuid4().hex[:8].upper()}",
                "note": "E2E manual refund confirmed",
                "refundMethod": "BANK_TRANSFER",
                "proofMediaId": proof_media_id,
                "claimVersion": claim_ver,
            },
        )["data"]
        _assert(
            confirmed["refundStatus"] == "REFUNDED",
            f"expected REFUNDED, got {confirmed['refundStatus']}",
        )
        return f"order={order_id} return={return_id} proof={proof_media_id} stock={before_qty}->{after_deliver_qty}->{after_receive_qty} refund=REFUNDED"

    def _comm_cod_failed_delivery(self) -> str:
        prod_id = self.resolved["products"]["screwKitNoWarranty"]["id"]
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        before = self._get_product(prod_id)["availableQty"]
        # RESELLABLE restores stock
        o1 = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            extra_headers={"Idempotency-Key": f"e2e-fail-resell-{uuid.uuid4().hex}"},
            body={
                "items": [{"productId": prod_id, "quantity": 1}],
                "shippingAddress": "123 Le Loi, Q1",
                "paymentMethod": "COD",
            },
        )["data"]
        self.client.request(
            "POST",
            f"/api/v1/orders/{o1['id']}/dispatch",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"note": "dispatch"},
        )
        self.client.request(
            "POST",
            f"/api/v1/orders/{o1['id']}/delivery-failed-return",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"condition": "RESELLABLE", "reason": "E2E customer unreachable"},
        )
        after_resell = self._get_product(prod_id)["availableQty"]
        _assert(
            after_resell == before,
            f"RESELLABLE failed delivery stock mismatch: {after_resell} != {before}",
        )
        # DAMAGED does NOT restore stock
        o2 = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            extra_headers={"Idempotency-Key": f"e2e-fail-dmg-{uuid.uuid4().hex}"},
            body={
                "items": [{"productId": prod_id, "quantity": 1}],
                "shippingAddress": "123 Le Loi, Q1",
                "paymentMethod": "COD",
            },
        )["data"]
        self.client.request(
            "POST",
            f"/api/v1/orders/{o2['id']}/dispatch",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"note": "dispatch"},
        )
        self.client.request(
            "POST",
            f"/api/v1/orders/{o2['id']}/delivery-failed-return",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"condition": "DAMAGED", "reason": "E2E damaged in transit"},
        )
        after_dmg = self._get_product(prod_id)["availableQty"]
        _assert(
            after_dmg == before - 1,
            f"DAMAGED failed delivery must not restock: {after_dmg} != {before - 1}",
        )
        return f"resellable={before}->{after_resell}, damaged={before}->{after_dmg}"

    def _comm_manual_refund_takeover(self) -> str:
        prod_id = self.resolved["products"]["screwKitNoWarranty"]["id"]
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        order = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            extra_headers={"Idempotency-Key": f"e2e-takeover-{uuid.uuid4().hex}"},
            body={
                "items": [{"productId": prod_id, "quantity": 1}],
                "shippingAddress": "123 Le Loi, Q1",
                "paymentMethod": "COD",
            },
        )["data"]
        oid = order["id"]
        lid = order["lines"][0]["id"]
        self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/dispatch",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"note": "dispatch"},
        )
        self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/cod-deliver",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"collectedAmount": order["totalAmount"], "note": "paid"},
        )
        ret = self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/lines/{lid}/returns",
            self.tokens["customerA"],
            body={"returnType": "REFUND", "quantity": 1, "reason": "E2E takeover"},
        )["data"]
        rid = ret["id"]
        self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/returns/{rid}/resolve",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"action": "APPROVE", "resolutionNote": "ok"},
        )
        self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/returns/{rid}/receive",
            self.tokens["ownerA"],
            org_id=org_a_id,
            body={"condition": "RESELLABLE", "inspectionNote": "ok"},
        )
        # Negative RBAC check: ORG_ADMIN (ownerA2) MUST receive 403!
        _expect_status(
            lambda: self.client.request(
                "POST",
                f"/api/v1/orders/{oid}/returns/{rid}/claim-manual-refund",
                self.tokens["ownerA2"],
                org_id=org_a_id,
            ),
            {403},
            "ORG_ADMIN claim-manual-refund must be 403",
        )
        # ORG_OWNER claims -> Global Admin (PERSONAL mode) takes over
        claimed = self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/returns/{rid}/claim-manual-refund",
            self.tokens["ownerA"],
            org_id=org_a_id,
        )["data"]
        taken = self.client.request(
            "POST",
            f"/api/v1/orders/{oid}/returns/{rid}/takeover-manual-refund",
            self.tokens["admin"],
            body={
                "statementChecked": True,
                "note": "E2E Global Admin takeover",
                "expectedClaimVersion": claimed.get("claimVersion", 1),
            },
        )["data"]
        _assert(
            taken.get("claimVersion", 0) > claimed.get("claimVersion", 0),
            "claimVersion did not increment on takeover",
        )
        return f"orgAdmin=403 ownerClaim={claimed.get('claimVersion')}->adminTakeover={taken.get('claimVersion')}"

    def _comm_vnpay_checkout(self) -> str:
        prod_id = self.resolved["products"]["screwKitNoWarranty"]["id"]
        order = self.client.request(
            "POST",
            "/api/v1/orders",
            self.tokens["customerA"],
            body={
                "items": [{"productId": prod_id, "quantity": 1}],
                "shippingAddress": "123 Le Loi, Q1, HCMC",
                "paymentMethod": "VNPAY",
            },
            extra_headers={"Idempotency-Key": f"e2e-vnpay-{uuid.uuid4().hex}"},
        )["data"]
        order_id = order["id"]
        attempt = self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/payment-attempts",
            self.tokens["customerA"],
            extra_headers={"Idempotency-Key": f"e2e-vnpay-pay-{uuid.uuid4().hex}"},
            body={},
        )["data"]
        pay_url = attempt.get("paymentUrl", "")
        _assert(
            pay_url.startswith("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html"),
            f"unexpected payUrl: {pay_url[:80]}",
        )
        _assert("vnp_SecureHash=" in pay_url, "missing vnp_SecureHash")
        self.client.request(
            "POST",
            f"/api/v1/orders/{order_id}/cancel",
            self.tokens["customerA"],
            body={"reason": "E2E cleanup"},
        )
        return f"order={order_id} sandboxUrlVerified=true"

    # ------------------------------------------------------------------
    # 4. Booking B1-B4, Notification, Review & Media Journeys
    # ------------------------------------------------------------------
    def _poll_until(
        self, predicate, *, timeout_sec: float = 12.0, interval_sec: float = 0.4
    ):
        deadline = time.monotonic() + timeout_sec
        last_val = None
        while time.monotonic() < deadline:
            last_val = predicate()
            if last_val:
                return last_val
            time.sleep(interval_sec)
        return last_val

    def _ensure_customer_a_address(self, actor="customerA") -> str:
        tok = self.tokens[actor]
        wards = _items(self.client.request("GET", "/api/v1/locations/79/wards", tok))
        ward_code = next(
            (
                w.get("officialCode") or w.get("code")
                for w in wards
                if (w.get("officialCode") or w.get("code")) == "26734"
            ),
            (wards[0].get("officialCode") or wards[0].get("code"))
            if wards
            else "26734",
        )
        addrs = _items(self.client.request("GET", "/api/v1/addresses", tok))
        matched = next((a for a in addrs if a.get("locationCode") == ward_code), None)
        if matched is not None:
            return str(matched["id"])
        created = self.client.request(
            "POST",
            "/api/v1/addresses",
            tok,
            body={
                "label": "E2E Home Q1",
                "recipientName": "E2E Customer A",
                "phoneNumber": "0909123456",
                "addressLine": "123 Le Loi, Q1",
                "locationCode": ward_code,
                "defaultShipping": True,
            },
        )["data"]
        return str(created["id"])

    def suite_booking(self) -> None:
        self.run_case(
            "booking",
            "eligible_services_and_catalog_query",
            self._booking_eligible_services,
        )
        self.run_case(
            "booking",
            "fixed_booking_full_lifecycle_care_review_and_notification",
            self._booking_fixed_full_lifecycle,
        )
        self.run_case(
            "booking",
            "cancel_and_cross_customer_isolation",
            self._booking_cancel_and_isolation,
        )
        self.run_case(
            "booking",
            "waiting_for_parts_and_resume_lifecycle",
            self._booking_waiting_for_parts_resume,
        )
        self.run_case(
            "media",
            "private_evidence_cross_tenant_rejected",
            self._media_private_cross_tenant_rejected,
        )

    def _booking_eligible_services(self) -> str:
        tok = self.tokens["customerA"]
        items = _items(
            self.client.request(
                "GET",
                "/api/v1/services/eligible?category=AC_CLEANING_MAINTENANCE&provinceCode=79&wardCode=26734",
                tok,
            )
        )
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        found = any(item.get("providerId") == org_a_id for item in items)
        _assert(
            found,
            f"orgA ({org_a_id}) offering not found in eligible services ({len(items)} returned)",
        )
        return f"eligibleOfferings={len(items)} orgAFound=true"

    def _upload_work_evidence(self, booking_id: str, token: str, org_id: str) -> str:
        png_bytes = bytes.fromhex(
            "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
            "0000000a49444154789c63000100000500010d0a2db40000000049454e44ae426082"
        )
        boundary = f"----E2EBoundary{uuid.uuid4().hex}"
        body = (
            (
                f"--{boundary}\r\n"
                f'Content-Disposition: form-data; name="file"; filename="e2e-completion.png"\r\n'
                f"Content-Type: image/png\r\n\r\n"
            ).encode()
            + png_bytes
            + f"\r\n--{boundary}--\r\n".encode()
        )
        req = urllib.request.Request(
            f"{self.gateway_url}/api/v1/bookings/{booking_id}/work-evidence",
            data=body,
            headers={
                "Authorization": f"Bearer {token}",
                "X-Organization-Id": org_id,
                "Content-Type": f"multipart/form-data; boundary={boundary}",
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=15) as resp:
            parsed = json.loads(resp.read().decode("utf-8"))
        return str(parsed["data"]["id"])

    def _fixed_payload(self, day_offset, note, addr_id, hour_utc, device_id):
        off = self.resolved["serviceOfferings"]["acCleaningFixed"]
        dev = self.resolved["devices"]["deviceAcA1"] if device_id is DEFAULT_DEVICE else {}
        start_dt = (datetime.now(UTC) + timedelta(days=day_offset)).replace(
            hour=hour_utc, minute=0, second=0, microsecond=0
        )
        if start_dt <= datetime.now(UTC) + timedelta(minutes=30):
            start_dt = start_dt + timedelta(days=1)
        end_dt = start_dt + timedelta(minutes=90)
        req_id = f"e2e-bk-{uuid.uuid4().hex}"
        payload = {
            "serviceId": off["id"],
            "deviceType": dev.get("deviceType", "AC"),
            "serviceAddressId": addr_id,
            "preferredStart": start_dt.isoformat().replace("+00:00", "Z"),
            "preferredEnd": end_dt.isoformat().replace("+00:00", "Z"),
            "address": "123 Le Loi, Q1",
            "notes": note,
            "purpose": "MAINTENANCE",
            "clientRequestId": req_id,
        }
        if device_id is not OMIT_DEVICE:
            payload["deviceId"] = dev["id"] if device_id is DEFAULT_DEVICE else device_id
        return payload

    def _create_fixed_booking(
        self, day_offset: int, note: str, *, hour_utc: int = 2, device_id=DEFAULT_DEVICE,
        actor="customerA", retry=True
    ) -> dict[str, Any]:
        tok_a = self.tokens[actor]
        addr_id = self._ensure_customer_a_address(actor)
        payload = self._fixed_payload(day_offset, note, addr_id, hour_utc, device_id)
        bk1 = self.client.request("POST", "/api/v1/bookings", tok_a, body=payload)[
            "data"
        ]
        if retry:
            # Verify clientRequestId idempotency returns same booking
            bk2 = self.client.request("POST", "/api/v1/bookings", tok_a, body=payload)[
                "data"
            ]
            _assert(
                bk1["id"] == bk2["id"],
                f"clientRequestId idempotency failed: {bk1['id']} != {bk2['id']}",
            )
        if device_id is not DEFAULT_DEVICE:
            saved = self.client.request("GET", f"/api/v1/bookings/{bk1['id']}", tok_a)["data"]
            expected = None if device_id is OMIT_DEVICE else device_id
            _assert(saved["id"] == bk1["id"] and saved.get("deviceId") == expected,
                    "QA48: persisted device mismatch")
        return bk1

    def _pages(self, path, token):
        for page in range(1, 101):
            response = self.client.request("GET", f"{path}?page={page}&size=50", token)
            data = response["data"]
            rows = data if isinstance(data, list) else data["items"]
            yield from rows
            total = data.get("pagination", {}).get("totalPages") if isinstance(data, dict) else None
            if (page >= total if total is not None else len(rows) < 50):
                return
        raise AssertionError("Pagination exceeded 100 pages")

    def check_qa56(self, booking_id, foreign_device_id):
        owner, other = self.tokens["customerA"], self.tokens["customerB"]
        path = f"/api/v1/bookings/{booking_id}"
        history = f"/api/v1/devices/{foreign_device_id}/care-history"
        before = self.client.request("GET", path, owner)["data"]
        _assert(before["status"] == "ACCEPTED" and not before.get("deviceId"), "QA56 fixture")
        records = {row["id"] for row in self._pages(history, other)}
        try:
            self.client.request("POST", path + "/link-device", owner, body={"deviceId": foreign_device_id})
        except GatewayHttpError as exc:
            _assert(exc.status == 409 and "DEVICE_REFERENCE_INVALID" in exc.body
                    and foreign_device_id not in exc.body, "QA56 unexpected error")
        else:
            raise AssertionError("QA56 foreign link accepted")
        after = self.client.request("GET", path, owner)["data"]
        _assert(after["version"] == before["version"] and not after.get("deviceId")
                and after["status"] == "ACCEPTED", "QA56 booking changed")
        _assert(records == {row["id"] for row in self._pages(history, other)}, "QA56 care changed")


    def _booking_fixed_full_lifecycle(self, *, unlinked_hour=None) -> str:
        tok_a = self.tokens["customerA"]
        tok_b = self.tokens["customerB"]
        tok_owner = self.tokens["ownerA"]
        tok_tech1 = self.tokens["techA1"]
        tok_tech2 = self.tokens["techA2"]
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        tech1_id = self.resolved["technicians"]["techA1"]["id"]
        dev_id = self.resolved["devices"]["deviceAcA1"]["id"]

        care_before = len(
            _items(
                self.client.request(
                    "GET",
                    f"/api/v1/devices/{dev_id}/care-history?page=1&size=50",
                    tok_a,
                )
            )
        )

        bk = self._create_fixed_booking(
            day_offset=0, hour_utc=unlinked_hour if unlinked_hour is not None else 9,
            note="E2E B1 Full Lifecycle", device_id=OMIT_DEVICE if unlinked_hour is not None else DEFAULT_DEVICE
        )
        bk_id = bk["id"]

        # Review must be rejected before completion
        pre_elig = self.client.request(
            "GET", f"/api/v1/service-reviews/eligibility/{bk_id}", tok_a
        )["data"]
        _assert(
            not pre_elig.get("eligible"),
            f"review must not be eligible before completion: {pre_elig}",
        )

        # Ensure techA1 is assigned (manual assign if unassigned/planned to guarantee OFFERED state)
        if bk.get("assignmentStatus") not in ("OFFERED", "COMMITTED"):
            bk = self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/assign",
                tok_owner,
                org_id=org_a_id,
                extra_headers={"If-Match": f'"v{bk["version"]}"'},
                body={"technicianId": tech1_id, "reason": "E2E dispatch techA1"},
            )["data"]

        # Negative RBAC: dispatch staff (ownerA) and wrong tech (techA2) MUST be rejected on offer-accept
        _expect_status(
            lambda: self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/offer-accept",
                tok_owner,
                org_id=org_a_id,
                body={},
            ),
            {403},
            "ownerA dispatch staff cannot accept technician offer",
        )
        _expect_status(
            lambda: self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/offer-accept",
                tok_tech2,
                org_id=org_a_id,
                body={},
            ),
            {403},
            "wrong technician techA2 cannot accept techA1 offer",
        )

        # Assigned technician accepts offer -> COMMITTED
        if bk.get("assignmentStatus") != "COMMITTED":
            bk = self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/offer-accept",
                tok_tech1,
                org_id=org_a_id,
                extra_headers={"If-Match": f'"v{bk["version"]}"'},
                body={},
            )["data"]
        _assert(
            bk.get("assignmentStatus") == "COMMITTED",
            f"expected COMMITTED, got {bk.get('assignmentStatus')}",
        )

        # Technician appends work update (CHECKED_IN -> IN_PROGRESS)
        bk = self.client.request(
            "POST",
            f"/api/v1/bookings/{bk_id}/work-updates",
            tok_tech1,
            org_id=org_a_id,
            extra_headers={
                "If-Match": f'"v{bk["version"]}"',
                "Idempotency-Key": f"e2e-wu-in-{uuid.uuid4().hex}",
            },
            body={"kind": "IN_PROGRESS", "note": "KTV da bat dau ve sinh may lanh"},
        )["data"]
        _assert(
            bk.get("status") == "IN_PROGRESS",
            f"expected IN_PROGRESS, got {bk.get('status')}",
        )

        # Technician uploads completion photo evidence (D-11.2) and submits completion -> COMPLETED_PENDING_ACCEPTANCE
        ev_id = self._upload_work_evidence(bk_id, tok_tech1, org_a_id)
        bk = self.client.request(
            "POST",
            f"/api/v1/bookings/{bk_id}/complete",
            tok_tech1,
            org_id=org_a_id,
            extra_headers={"If-Match": f'"v{bk["version"]}"'},
            body={
                "workSummary": "Da ve sinh dan lanh va kiem tra gas on dinh",
                "evidenceIds": [ev_id],
            },
        )["data"]
        _assert(
            bk.get("status") in ("COMPLETED_PENDING_ACCEPTANCE", "COMPLETED"),
            f"expected COMPLETED_PENDING_ACCEPTANCE/COMPLETED, got {bk.get('status')}",
        )

        # Customer accepts completion -> COMPLETED
        if bk.get("status") != "COMPLETED":
            headers = {"If-Match": f'"v{bk["version"]}"', "Idempotency-Key": f"e2e-acc-{uuid.uuid4().hex}"}
            for _ in range(2):
                bk = self.client.request("POST", f"/api/v1/bookings/{bk_id}/accept", tok_a,
                                         extra_headers=headers, body={"note": "Khach hang nghiem thu hai long"})["data"]
                _assert(bk["id"] == bk_id and bk["status"] in ("ACCEPTED", "COMPLETED"), "Acceptance retry mismatch")
        _assert(
            bk.get("status") in ("ACCEPTED", "COMPLETED"),
            f"expected ACCEPTED/COMPLETED, got {bk.get('status')}",
        )

        if unlinked_hour is not None:
            _assert(bk["status"] == "ACCEPTED" and not bk.get("deviceId"), "Expected unlinked ACCEPTED")
            return bk_id

        # Downstream 1: Bounded poll for Household CareRecord
        def linked_care():
            return [row for row in self._pages(f"/api/v1/devices/{dev_id}/care-history", tok_a)
                    if row.get("bookingId") == bk_id and row.get("deviceId") == dev_id]

        matches = self._poll_until(linked_care, timeout_sec=10.0)
        _assert(len(matches or []) == 1, "FS-15 missing or duplicate care after 10s")
        care_after = len(matches)

        # Downstream 2: Review eligibility + create + duplicate 409 + cross-customer 403
        post_elig = self.client.request(
            "GET", f"/api/v1/service-reviews/eligibility/{bk_id}", tok_a
        )["data"]
        _assert(
            post_elig.get("eligible") is True,
            f"expected review eligible=true after completion: {post_elig}",
        )
        rev = self.client.request(
            "POST",
            "/api/v1/service-reviews",
            tok_a,
            body={
                "bookingId": bk_id,
                "providerId": org_a_id,
                "rating": 5,
                "comment": "Dich vu rat tot va dung gio",
            },
        )["data"]
        _expect_status(
            lambda: self.client.request(
                "POST",
                "/api/v1/service-reviews",
                tok_a,
                body={
                    "bookingId": bk_id,
                    "providerId": org_a_id,
                    "rating": 4,
                    "comment": "Duplicate review",
                },
            ),
            {409},
            "duplicate review must be rejected",
        )
        _expect_status(
            lambda: self.client.request(
                "POST",
                "/api/v1/service-reviews",
                tok_b,
                body={
                    "bookingId": bk_id,
                    "providerId": org_a_id,
                    "rating": 1,
                    "comment": "Cross-customer review",
                },
            ),
            {403, 404, 409},
            "customerB cannot review customerA booking",
        )

        # Downstream 3: Notification inbox + mark read + cross-customer isolation
        def related_notifications():
            return [row for row in self._pages("/api/v1/notifications", tok_a)
                    if bk_id in (row.get("deeplink") or "")]

        notifs = self._poll_until(related_notifications, timeout_sec=10.0)
        _assert(bool(notifs), "FS-15 no booking deeplink after 10s")
        _assert([r["id"] for r in linked_care()] == [matches[0]["id"]], "FS-15 care changed")
        notif_count = len(notifs)
        if notifs:
            first_nid = notifs[0]["id"]
            self.client.request(
                "POST", f"/api/v1/notifications/{first_nid}/read", tok_a
            )
            _expect_status(
                lambda: self.client.request(
                    "POST", f"/api/v1/notifications/{first_nid}/read", tok_b
                ),
                {403, 404},
                "customerB cannot mark customerA notification read",
            )

        return (
            f"booking={bk_id} status=COMPLETED careBefore={care_before} matchingCare={care_after} "
            f"review={rev['id']} notifs={notif_count}"
        )

    def _booking_cancel_and_isolation(self) -> str:
        tok_a = self.tokens["customerA"]
        tok_b = self.tokens["customerB"]
        address = self._ensure_customer_a_address()
        for day in range(4, 18):
            payload = self._fixed_payload(day, "E2E B2 Cancel Test", address, 2, DEFAULT_DEVICE)
            preview = self.client.request("POST", "/api/v1/bookings/availability-preview", tok_a,
                body={k: payload[k] for k in ("serviceId", "serviceAddressId", "deviceId",
                                              "preferredStart", "preferredEnd")})["data"]
            if preview["status"] == "AVAILABLE":
                bk = self._create_fixed_booking(day_offset=day, note="E2E B2 Cancel Test")
                break
        else:
            raise RuntimeError("BLOCKED: no available cancellation fixture")
        bk_id = bk["id"]
        _expect_status(
            lambda: self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/cancel",
                tok_b,
                body={"reason": "Unauthorized cancel"},
            ),
            {403, 404},
            "customerB cannot cancel customerA booking",
        )
        cancelled = self.client.request(
            "POST",
            f"/api/v1/bookings/{bk_id}/cancel",
            tok_a,
            extra_headers={"If-Match": f'"v{bk["version"]}"'},
            body={"reason": "E2E customer cancel"},
        )["data"]
        _assert(
            cancelled.get("status") == "CANCELLED",
            f"expected CANCELLED, got {cancelled.get('status')}",
        )
        return f"booking={bk_id} status=CANCELLED crossCustomerBlocked=true"

    def _booking_waiting_for_parts_resume(self) -> str:
        tok_owner = self.tokens["ownerA"]
        tok_tech1 = self.tokens["techA1"]
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        tech1_id = self.resolved["technicians"]["techA1"]["id"]

        # Create booking at 14:00 ICT today (07:00 UTC, within 24h & clear of 12:00-13:00 break)
        bk = self._create_fixed_booking(
            day_offset=0, hour_utc=7, note="E2E B4 Waiting For Parts"
        )
        bk_id = bk["id"]
        if bk.get("status") != "ASSIGNED":
            bk = self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/assign",
                tok_owner,
                org_id=org_a_id,
                extra_headers={"If-Match": f'"v{bk["version"]}"'},
                body={"technicianId": tech1_id, "reason": "E2E B4 dispatch"},
            )["data"]
        if bk.get("assignmentStatus") != "COMMITTED":
            bk = self.client.request(
                "POST",
                f"/api/v1/bookings/{bk_id}/offer-accept",
                tok_tech1,
                org_id=org_a_id,
                extra_headers={"If-Match": f'"v{bk["version"]}"'},
                body={},
            )["data"]
        bk = self.client.request(
            "POST",
            f"/api/v1/bookings/{bk_id}/work-updates",
            tok_tech1,
            org_id=org_a_id,
            extra_headers={
                "If-Match": f'"v{bk["version"]}"',
                "Idempotency-Key": f"e2e-b4-in-{uuid.uuid4().hex}",
            },
            body={"kind": "IN_PROGRESS", "note": "Bat dau kiem tra linh kien"},
        )["data"]
        bk = self.client.request(
            "POST",
            f"/api/v1/bookings/{bk_id}/waiting-for-parts",
            tok_tech1,
            org_id=org_a_id,
            extra_headers={"If-Match": f'"v{bk["version"]}"'},
            body={"reason": "Cho linh kien tu kho"},
        )["data"]
        _assert(
            bk.get("status") == "WAITING_FOR_PARTS",
            f"expected WAITING_FOR_PARTS, got {bk.get('status')}",
        )
        bk = self.client.request(
            "POST",
            f"/api/v1/bookings/{bk_id}/resume-from-parts",
            tok_owner,
            org_id=org_a_id,
            extra_headers={"If-Match": f'"v{bk["version"]}"'},
            body={"technicianId": tech1_id, "note": "Da co linh kien, tiep tuc sua"},
        )["data"]
        _assert(
            bk.get("status") == "IN_PROGRESS",
            f"expected IN_PROGRESS after resume, got {bk.get('status')}",
        )
        return f"booking={bk_id} WAITING_FOR_PARTS->IN_PROGRESS"

    def _media_private_cross_tenant_rejected(self) -> str:
        org_a_id = self.resolved["organizations"]["orgA"]["id"]
        org_b_id = self.resolved["organizations"]["orgB"]["id"]
        tok_owner_a = self.tokens["ownerA"]
        tok_owner_b = self.tokens["ownerB"]
        tok_cust_b = self.tokens["customerB"]

        png_bytes = bytes.fromhex(
            "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
            "0000000a49444154789c63000100000500010d0a2db40000000049454e44ae426082"
        )
        init_up = self.client.request(
            "POST",
            "/api/v1/media/uploads/init",
            tok_owner_a,
            org_id=org_a_id,
            body={
                "purpose": "PRIVATE_EVIDENCE",
                "fileName": "e2e-private-check.png",
                "contentType": "image/png",
                "expectedSizeBytes": len(png_bytes),
                "organizationId": org_a_id,
            },
        )["data"]
        media_id = init_up["mediaId"]
        upload_url = init_up["uploadUrl"]
        if upload_url.startswith("/"):
            upload_url = f"{self.gateway_url}{upload_url}"
        put_req = urllib.request.Request(
            upload_url,
            data=png_bytes,
            headers={
                "Content-Type": "image/png",
                "Authorization": f"Bearer {tok_owner_a}",
            },
            method="PUT",
        )
        with urllib.request.urlopen(put_req, timeout=15) as resp:
            _assert(200 <= resp.status < 300, f"media PUT failed: {resp.status}")
        self.client.request(
            "POST",
            f"/api/v1/media/uploads/{media_id}/confirm",
            tok_owner_a,
            org_id=org_a_id,
            body={},
        )

        # Cross-customer & cross-org access to private media MUST be rejected
        _expect_status(
            lambda: self.client.request("GET", f"/api/v1/media/{media_id}", tok_cust_b),
            {403, 404},
            "customerB cannot read orgA PRIVATE_EVIDENCE",
        )
        _expect_status(
            lambda: self.client.request(
                "GET", f"/api/v1/media/{media_id}", tok_owner_b, org_id=org_b_id
            ),
            {403, 404},
            "orgB cannot read orgA PRIVATE_EVIDENCE",
        )
        return f"media={media_id} crossTenantBlocked=true"

    # ------------------------------------------------------------------
    # 5. Live AI Agent Integration
    # ------------------------------------------------------------------
    def suite_ai_live(self) -> None:
        self.run_case("ai-live", "ai_api_ready_healthcheck", self._ai_ready)

    def _ai_ready(self) -> str:
        with urllib.request.urlopen(f"{self.ai_url}/ready", timeout=5) as resp:
            _assert(resp.status == 200, f"expected 200, got {resp.status}")
            body = json.loads(resp.read().decode("utf-8"))
        return f"ai-api /ready={body}"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--suite",
        default="all",
        choices=["security", "household", "commerce", "booking", "ai-live", "all"],
    )
    parser.add_argument("--seed-manifest", default="")
    parser.add_argument("--out", default="")
    args = parser.parse_args()

    e2e_dir = Path(__file__).resolve().parent.parent
    manifest_path = (
        Path(args.seed_manifest)
        if args.seed_manifest
        else (e2e_dir / "reports" / "resolved-seed.json")
    )
    if not manifest_path.exists():
        print(
            f"ERROR: Resolved seed manifest not found at {manifest_path}. Run 'e2e.ps1 seed' first.",
            file=sys.stderr,
        )
        return 2

    resolved = json.loads(manifest_path.read_text(encoding="utf-8"))
    gw_port = os.environ.get("E2E_GATEWAY_PORT", "18080")
    jwks_port = os.environ.get("E2E_JWKS_PORT", "18090")
    ai_port = os.environ.get("E2E_AI_PORT", "18000")
    runner = ScenarioRunner(
        resolved,
        os.environ.get("E2E_GATEWAY_URL", f"http://127.0.0.1:{gw_port}"),
        os.environ.get("E2E_JWKS_URL", f"http://127.0.0.1:{jwks_port}"),
        os.environ.get("E2E_AI_URL", f"http://127.0.0.1:{ai_port}"),
    )

    if args.suite in ("security", "all"):
        runner.suite_security()
    if args.suite in ("household", "all"):
        runner.suite_household()
    if args.suite in ("commerce", "all"):
        runner.suite_commerce()
    if args.suite in ("booking", "all"):
        runner.suite_booking()
    if args.suite in ("ai-live", "all"):
        runner.suite_ai_live()

    passed = sum(1 for r in runner.results if r["status"] == "PASS")
    failed = sum(1 for r in runner.results if r["status"] == "FAIL")
    summary = {
        "suite": args.suite,
        "executedAtUtc": datetime.now(UTC).isoformat(),
        "passed": passed,
        "failed": failed,
        "overallStatus": "FAIL" if failed > 0 else "PASS",
        "scenarios": runner.results,
    }
    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(
            json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
        )

    for r in runner.results:
        print(
            f"[{r['status']}] {r['suite']}::{r['scenario']} ({r['durationMs']}ms) - {r['detail']}"
        )
    print(
        f"SCENARIOS SUMMARY: passed={passed} failed={failed} status={summary['overallStatus']}"
    )
    return 1 if failed > 0 else 0


if __name__ == "__main__":
    sys.exit(main())
