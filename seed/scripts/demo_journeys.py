#!/usr/bin/env python3
"""Idempotent real business journey generator for HomeCare DEV/demo dataset.

Generates linked real business history via authorized Gateway APIs:
- COD checkout (CONFIRMED + UNPAID), cancel-before-dispatch, dispatch, atomic COD deliver + collect
- Failed delivery return (RESELLABLE restock vs DAMAGED no-restock)
- Partial return with explicit unitKey -> Approve (no premature restock) -> Receive
- Manual refund RBAC verification: ORG_ADMIN rejected 403; ORG_OWNER claim -> Global Admin (PERSONAL) takeover -> PRIVATE_EVIDENCE -> confirm-manual-refund
- VNPay Sandbox URL verification (explicitly labeled SANDBOX_URL_ONLY, never faking IPN!)
- Booking requests (fixed-price) with clientRequestId idempotency

Idempotency & safety contract:
- Enforces strict TargetConfig & manifest targetBinding validation (DEV Supabase Auth vs TEST local JWKS).
- Before creating/continuing any journey, verifies live persisted state via GET (only 404 means missing; unexpected errors raise).
- Re-running NEVER creates duplicate orders, bookings, or refunds.
"""

from __future__ import annotations

import json
import os
import sys
import urllib.request
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

API_ROOT = Path(__file__).resolve().parents[2]
E2E_SCRIPTS_DIR = API_ROOT / "e2e" / "scripts"
if str(E2E_SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(E2E_SCRIPTS_DIR))

from e2e_seed import GatewayHttpError, _items  # noqa: E402
from seed_dev import (  # noqa: E402
    DevAuthBlockedError,
    SeedClient,
    TargetConfig,
    atomic_write_json,
    build_target_config_from_env,
    validate_manifest_binding,
    validate_target_config,
)


def _assert(cond: bool, msg: str) -> None:
    if not cond:
        raise AssertionError(msg)


def _upload_private_evidence(
    client: SeedClient, token: str, org_id: str | None, file_name: str
) -> str:
    png_bytes = bytes.fromhex(
        "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
        "0000000a49444154789c63000100000500010d0a2db40000000049454e44ae426082"
    )
    body: dict[str, Any] = {
        "purpose": "PRIVATE_EVIDENCE",
        "fileName": file_name,
        "contentType": "image/png",
        "expectedSizeBytes": len(png_bytes),
    }
    if org_id:
        body["organizationId"] = org_id
    init_up = client.request(
        "POST", "/api/v1/media/uploads/init", token, org_id=org_id, body=body
    )["data"]
    media_id = init_up["mediaId"]
    upload_url = init_up["uploadUrl"]
    if upload_url.startswith("/"):
        upload_url = f"{client.gateway_url}{upload_url}"
    put_req = urllib.request.Request(
        upload_url,
        data=png_bytes,
        headers={"Content-Type": "image/png", "Authorization": f"Bearer {token}"},
        method="PUT",
    )
    with urllib.request.urlopen(put_req, timeout=15) as resp:
        _assert(200 <= resp.status < 300, f"media PUT failed: {resp.status}")
    client.request(
        "POST",
        f"/api/v1/media/uploads/{media_id}/confirm",
        token,
        org_id=org_id,
        body={},
    )
    return str(media_id)


def run_journeys(
    seed: dict[str, Any],
    cfg: TargetConfig,
    prev_manifest: dict[str, Any] | None = None,
    *,
    client: SeedClient | None = None,
    checkpoint_cb: Callable[[dict[str, Any]], None] | None = None,
) -> dict[str, Any]:
    validate_manifest_binding(seed, cfg)
    validate_manifest_binding(prev_manifest, cfg)
    client = client or SeedClient(cfg)
    tokens: dict[str, str] = {}
    for key, ident in seed["identities"].items():
        _, tok = client.mint_token(ident)
        tokens[key] = tok

    prev_journeys: dict[str, dict[str, Any]] = dict(
        (prev_manifest or {}).get("journeys", {})
    )
    journeys: dict[str, dict[str, Any]] = dict(prev_journeys)
    reused_count = 0
    created_count = 0

    def _build_manifest() -> dict[str, Any]:
        return {
            "datasetVersion": seed.get("datasetVersion", "1.0.0"),
            "executedAtUtc": datetime.now(UTC).isoformat(),
            "targetBinding": cfg.binding(),
            "gatewayUrl": cfg.gateway_url,
            "summary": {
                "totalJourneys": len(journeys),
                "createdThisRun": created_count,
                "reusedThisRun": reused_count,
            },
            "journeys": journeys,
        }

    def _checkpoint() -> None:
        if checkpoint_cb is not None:
            checkpoint_cb(_build_manifest())

    def is_order_persisted(
        scenario_key: str, expected_statuses: str | set[str], cust_key: str
    ) -> dict[str, Any] | None:
        nonlocal reused_count
        allowed = (
            {expected_statuses}
            if isinstance(expected_statuses, str)
            else expected_statuses
        )
        prev = journeys.get(scenario_key)
        if not prev or not prev.get("orderId"):
            return None
        try:
            live = client.request(
                "GET", f"/api/v1/orders/{prev['orderId']}", tokens[cust_key]
            )["data"]
            if live.get("status") in allowed:
                reused_count += 1
                return {
                    **prev,
                    "lastRunAction": "REUSED_EXISTING",
                    "verifiedStatus": live.get("status"),
                }
        except GatewayHttpError as exc:
            if exc.status != 404:
                raise
        return None

    # Pick non-installable products for COD journeys
    non_install_parts = [
        p
        for p in seed["products"].values()
        if not p["installable"] and p["sku"].startswith("DEMO-PRT-")
    ]
    org_sg_ac_id = seed["organizations"]["orgSgAc"]["id"]
    org_sg_ac_parts = [p for p in non_install_parts if p["orgKey"] == "orgSgAc"]
    if not org_sg_ac_parts:
        org_sg_ac_parts = non_install_parts

    # 1. COD Cancel-before-Dispatch (2 journeys)
    for i in range(2):
        skey = f"cod_cancel_{i + 1:02d}"
        cust_key = f"cust_{i + 1:02d}"
        existing = is_order_persisted(skey, "CANCELLED", cust_key)
        if existing:
            journeys[skey] = existing
            continue
        prod = org_sg_ac_parts[i % len(org_sg_ac_parts)]
        order = client.request(
            "POST",
            "/api/v1/orders",
            tokens[cust_key],
            extra_headers={"Idempotency-Key": f"demo-{skey}"},
            body={
                "items": [{"productId": prod["id"], "quantity": 1}],
                "shippingAddress": "123 Lê Lợi, Quận 1, TP. HCM",
                "paymentMethod": "COD",
            },
        )["data"]
        cancelled = client.request(
            "POST",
            f"/api/v1/orders/{order['id']}/cancel",
            tokens[cust_key],
            body={"reason": "Demo hủy đơn trước khi xuất hàng"},
        )["data"]
        _assert(cancelled["status"] == "CANCELLED", "expected CANCELLED")
        journeys[skey] = {
            "type": "COD_CANCEL_BEFORE_DISPATCH",
            "orderId": order["id"],
            "status": cancelled["status"],
            "lastRunAction": "CREATED",
        }
        created_count += 1

    # 2. COD Delivered & Collected (6 journeys across multiple customers)
    for i in range(6):
        skey = f"cod_delivered_{i + 1:02d}"
        cust_key = f"cust_{i + 3:02d}"
        existing = is_order_persisted(skey, "DELIVERED", cust_key)
        if existing:
            journeys[skey] = existing
            continue
        prod = non_install_parts[(i + 2) % len(non_install_parts)]
        ok = prod["orgKey"]
        org_id = seed["organizations"][ok]["id"]
        order = client.request(
            "POST",
            "/api/v1/orders",
            tokens[cust_key],
            extra_headers={"Idempotency-Key": f"demo-{skey}"},
            body={
                "items": [{"productId": prod["id"], "quantity": 1}],
                "shippingAddress": "88 Võ Văn Ngân, TP. Thủ Đức, TP. HCM",
                "paymentMethod": "COD",
            },
        )["data"]
        client.request(
            "POST",
            f"/api/v1/orders/{order['id']}/dispatch",
            tokens[f"owner_{ok}"],
            org_id=org_id,
            body={"note": "Demo xuất kho"},
        )
        delivered = client.request(
            "POST",
            f"/api/v1/orders/{order['id']}/cod-deliver",
            tokens[f"owner_{ok}"],
            org_id=org_id,
            body={
                "collectedAmount": order["totalAmount"],
                "note": "Demo giao đủ & thu đủ COD",
            },
        )["data"]
        _assert(
            delivered["status"] == "DELIVERED" and delivered["paymentStatus"] == "PAID",
            "COD deliver failed",
        )
        journeys[skey] = {
            "type": "COD_DELIVERED_PAID",
            "orderId": order["id"],
            "status": delivered["status"],
            "paymentStatus": delivered["paymentStatus"],
            "lastRunAction": "CREATED",
        }
        created_count += 1

    # 3. COD Failed Delivery Return — RESELLABLE (restocks) & DAMAGED (no restock)
    for cond_idx, condition in enumerate(("RESELLABLE", "DAMAGED")):
        skey = f"cod_failed_{condition.lower()}"
        cust_key = f"cust_{10 + cond_idx:02d}"
        existing = is_order_persisted(skey, "CANCELLED", cust_key)
        if existing:
            journeys[skey] = existing
            continue
        prod = org_sg_ac_parts[(cond_idx + 1) % len(org_sg_ac_parts)]
        before_qty = client.request("GET", f"/api/v1/products/{prod['id']}")["data"][
            "availableQty"
        ]
        order = client.request(
            "POST",
            "/api/v1/orders",
            tokens[cust_key],
            extra_headers={"Idempotency-Key": f"demo-{skey}"},
            body={
                "items": [{"productId": prod["id"], "quantity": 1}],
                "shippingAddress": "210 Phan Xích Long, Phú Nhuận, TP. HCM",
                "paymentMethod": "COD",
            },
        )["data"]
        client.request(
            "POST",
            f"/api/v1/orders/{order['id']}/dispatch",
            tokens["owner_orgSgAc"],
            org_id=org_sg_ac_id,
            body={"note": "Xuất giao COD"},
        )
        failed_ret = client.request(
            "POST",
            f"/api/v1/orders/{order['id']}/delivery-failed-return",
            tokens["owner_orgSgAc"],
            org_id=org_sg_ac_id,
            body={
                "condition": condition,
                "reason": f"Khách không nghe máy ({condition})",
            },
        )["data"]
        after_qty = client.request("GET", f"/api/v1/products/{prod['id']}")["data"][
            "availableQty"
        ]
        if condition == "RESELLABLE":
            _assert(
                after_qty == before_qty,
                f"RESELLABLE failed delivery must restore stock ({after_qty} != {before_qty})",
            )
        else:
            _assert(
                after_qty == before_qty - 1,
                f"DAMAGED failed delivery must NOT restore stock ({after_qty} != {before_qty - 1})",
            )
        journeys[skey] = {
            "type": f"COD_FAILED_DELIVERY_{condition}",
            "orderId": order["id"],
            "status": failed_ret["status"],
            "stockBefore": before_qty,
            "stockAfter": after_qty,
            "lastRunAction": "CREATED",
        }
        created_count += 1

    # 4. Partial Return + Manual Refund RBAC (ORG_ADMIN 403) + ORG_OWNER Claim -> Global Admin (PERSONAL) Takeover -> PRIVATE_EVIDENCE -> REFUNDED
    skey_takeover = "cod_partial_return_admin_takeover"
    prev_tk = journeys.get(skey_takeover)
    tk_reused = False
    if prev_tk and prev_tk.get("orderId") and prev_tk.get("returnId"):
        try:
            rets = _items(
                client.request(
                    "GET",
                    f"/api/v1/orders/{prev_tk['orderId']}/returns",
                    tokens["cust_12"],
                )
            )
            matched_ret = next(
                (r for r in rets if r["id"] == prev_tk["returnId"]), None
            )
            if matched_ret and matched_ret.get("refundStatus") == "REFUNDED":
                journeys[skey_takeover] = {
                    **prev_tk,
                    "lastRunAction": "REUSED_EXISTING",
                }
                reused_count += 1
                tk_reused = True
        except GatewayHttpError as exc:
            if exc.status != 404:
                raise
    if not tk_reused:
        prod = org_sg_ac_parts[0]
        order = client.request(
            "POST",
            "/api/v1/orders",
            tokens["cust_12"],
            extra_headers={"Idempotency-Key": f"demo-{skey_takeover}"},
            body={
                "items": [{"productId": prod["id"], "quantity": 2}],
                "shippingAddress": "18 Tràng Tiền, Hoàn Kiếm, Hà Nội",
                "paymentMethod": "COD",
            },
        )["data"]
        order_id = order["id"]
        line_id = order["lines"][0]["id"]
        if order.get("status") == "CONFIRMED":
            client.request(
                "POST",
                f"/api/v1/orders/{order_id}/dispatch",
                tokens["owner_orgSgAc"],
                org_id=org_sg_ac_id,
                body={"note": "Xuất kho"},
            )
            order = client.request("GET", f"/api/v1/orders/{order_id}", tokens["cust_12"])["data"]
        if order.get("status") != "DELIVERED":
            client.request(
                "POST",
                f"/api/v1/orders/{order_id}/cod-deliver",
                tokens["owner_orgSgAc"],
                org_id=org_sg_ac_id,
                body={
                    "collectedAmount": order["totalAmount"],
                    "note": "Đã giao 2 sản phẩm & thu tiền",
                },
            )
        # Reconcile persisted returns BEFORE creating another return (prevents duplicate returns & repeated refunds!)
        unit_key = f"{line_id}:1"
        existing_rets = _items(
            client.request("GET", f"/api/v1/orders/{order_id}/returns", tokens["cust_12"])
        )
        ret = existing_rets[0] if existing_rets else None
        if ret is not None and ret.get("refundStatus") == "REFUNDED":
            journeys[skey_takeover] = {
                "type": "PARTIAL_RETURN_ADMIN_TAKEOVER_REFUND",
                "orderId": order_id,
                "returnId": ret["id"],
                "unitKey": unit_key,
                "refundStatus": "REFUNDED",
                "lastRunAction": "REUSED_EXISTING",
            }
            reused_count += 1
            _checkpoint()
        else:
            if ret is None:
                ret = client.request(
                    "POST",
                    f"/api/v1/orders/{order_id}/lines/{line_id}/returns",
                    tokens["cust_12"],
                    body={
                        "returnType": "REFUND",
                        "quantity": 1,
                        "reason": "Trả 1 sản phẩm bị lỗi",
                        "unitKeys": [unit_key],
                    },
                )["data"]
            ret_id = ret["id"]
            journeys[skey_takeover] = {
                "type": "PARTIAL_RETURN_ADMIN_TAKEOVER_REFUND",
                "orderId": order_id,
                "returnId": ret_id,
                "unitKey": unit_key,
                "refundStatus": ret.get("refundStatus", "PENDING"),
                "lastRunAction": "IN_PROGRESS",
            }
            _checkpoint()
            ret_status = (ret.get("status") or "").upper()
            if ret_status in ("", "REQUESTED", "PENDING"):
                ret = client.request(
                    "POST",
                    f"/api/v1/orders/{order_id}/returns/{ret_id}/resolve",
                    tokens["owner_orgSgAc"],
                    org_id=org_sg_ac_id,
                    body={"action": "APPROVE", "resolutionNote": "Chấp thuận trả hàng"},
                )["data"]
                ret_status = (ret.get("status") or "APPROVED").upper()
            if ret_status not in ("RECEIVED", "COMPLETED") and not ret.get("receivedAt"):
                client.request(
                    "POST",
                    f"/api/v1/orders/{order_id}/returns/{ret_id}/receive",
                    tokens["owner_orgSgAc"],
                    org_id=org_sg_ac_id,
                    body={"condition": "RESELLABLE", "inspectionNote": "Hàng còn nguyên hộp"},
                )
            # Verify ORG_ADMIN is REJECTED (403) per CommerceAccessPolicy.assertCanConfirmManualRefund!
            org_admin_rejected_403 = False
            try:
                client.request(
                    "POST",
                    f"/api/v1/orders/{order_id}/returns/{ret_id}/claim-manual-refund",
                    tokens["orgAdmin_orgSgAc"],
                    org_id=org_sg_ac_id,
                )
            except GatewayHttpError as exc:
                if exc.status == 403:
                    org_admin_rejected_403 = True
                else:
                    raise
            _assert(
                org_admin_rejected_403,
                "ORG_ADMIN MUST be rejected with 403 on manual refund claim!",
            )

            # ORG_OWNER claims manual refund
            claimed = client.request(
                "POST",
                f"/api/v1/orders/{order_id}/returns/{ret_id}/claim-manual-refund",
                tokens["owner_orgSgAc"],
                org_id=org_sg_ac_id,
            )["data"]
            claim_ver = claimed.get("claimVersion", 1)

            # Global Admin (PERSONAL mode, no X-Organization-Id) takes over manual refund!
            taken = client.request(
                "POST",
                f"/api/v1/orders/{order_id}/returns/{ret_id}/takeover-manual-refund",
                tokens["demoAdmin"],
                body={
                    "statementChecked": True,
                    "note": "Quản trị viên tiếp quản xử lý hoàn tiền thay chủ cửa hàng",
                    "expectedClaimVersion": claim_ver,
                },
            )["data"]
            new_claim_ver = taken.get("claimVersion", claim_ver + 1)
            committed_rets = _items(
                client.request(
                    "GET", f"/api/v1/orders/{order_id}/returns", tokens["demoAdmin"]
                )
            )
            entity_ver = next(r for r in committed_rets if r["id"] == ret_id)["version"]
            proof_id = _upload_private_evidence(
                client, tokens["demoAdmin"], None, "demo-admin-refund-proof.png"
            )
            confirmed = client.request(
                "POST",
                f"/api/v1/orders/{order_id}/returns/{ret_id}/confirm-manual-refund",
                tokens["demoAdmin"],
                extra_headers={"If-Match": f'"v{entity_ver}"'},
                body={
                    "reference": "DEMO-BANK-TAKEOVER-001",
                    "note": "Hoàn tiền thành công sau khi Admin tiếp quản",
                    "refundMethod": "BANK_TRANSFER",
                    "proofMediaId": proof_id,
                    "claimVersion": new_claim_ver,
                },
            )["data"]
            _assert(
                confirmed["refundStatus"] == "REFUNDED",
                "expected REFUNDED after Admin takeover",
            )
            journeys[skey_takeover] = {
                "type": "PARTIAL_RETURN_ADMIN_TAKEOVER_REFUND",
                "orderId": order_id,
                "returnId": ret_id,
                "unitKey": unit_key,
                "orgAdminRejected403": org_admin_rejected_403,
                "proofMediaId": proof_id,
                "refundStatus": confirmed["refundStatus"],
                "lastRunAction": "CREATED",
            }
            created_count += 1
            _checkpoint()

    # 5. VNPay Sandbox Checkout URL Verification (explicitly labeled SANDBOX_URL_ONLY, no fake IPN)
    skey_vnp = "vnpay_sandbox_url_01"
    existing_vnp = is_order_persisted(
        skey_vnp,
        {"AWAITING_PAYMENT", "PENDING_PAYMENT", "EXPIRED", "CANCELLED"},
        "cust_13",
    )
    if existing_vnp:
        journeys[skey_vnp] = existing_vnp
    else:
        prod = non_install_parts[0]
        order = client.request(
            "POST",
            "/api/v1/orders",
            tokens["cust_13"],
            extra_headers={"Idempotency-Key": f"demo-{skey_vnp}"},
            body={
                "items": [{"productId": prod["id"], "quantity": 1}],
                "shippingAddress": "62 Xuân Thủy, Cầu Giấy, Hà Nội",
                "paymentMethod": "VNPAY",
            },
        )["data"]
        attempt = client.request(
            "POST",
            f"/api/v1/orders/{order['id']}/payment-attempts",
            tokens["cust_13"],
            extra_headers={"Idempotency-Key": f"demo-{skey_vnp}-pay"},
            body={},
        )["data"]
        pay_url = attempt.get("paymentUrl", "")
        _assert(
            pay_url.startswith("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html")
            and "vnp_SecureHash=" in pay_url,
            "invalid VNPay sandbox URL",
        )
        journeys[skey_vnp] = {
            "type": "VNPAY_SANDBOX_URL_ONLY",
            "orderId": order["id"],
            "status": order["status"],
            "ipnSimulated": False,
            "lastRunAction": "CREATED",
        }
        created_count += 1

    # 6. Fixed-Price Bookings (6 bookings across future days, idempotent via persisted lookup + clientRequestId)
    fixed_offs = [
        o
        for o in seed["serviceOfferings"].values()
        if o["priceType"] == "FIXED"
        and o["publicationStatus"] == "PUBLISHED"
        and o["orgKey"] == "orgSgAc"
        and o["category"] == "AC_CLEANING_MAINTENANCE"
    ]
    base_start = (datetime.now(UTC) + timedelta(days=3)).replace(
        hour=2, minute=0, second=0, microsecond=0
    )  # 09:00 ICT
    for i in range(6):
        skey = f"booking_fixed_{i + 1:02d}"
        cust_key = f"cust_{i + 1:02d}"
        note_marker = f"Đặt lịch bảo dưỡng định kỳ mẫu #{i + 1}"
        prev_bk = journeys.get(skey)
        if prev_bk and prev_bk.get("bookingId"):
            try:
                live_bk = client.request(
                    "GET", f"/api/v1/bookings/{prev_bk['bookingId']}", tokens[cust_key]
                )["data"]
                journeys[skey] = {
                    **prev_bk,
                    "verifiedStatus": live_bk.get("status"),
                    "lastRunAction": "REUSED_EXISTING",
                }
                reused_count += 1
                continue
            except GatewayHttpError as exc:
                if exc.status != 404:
                    raise
        # Also check existing bookings by notes in case prior run succeeded before manifest save
        existing_bks = _items(
            client.request("GET", "/api/v1/bookings?page=1&size=50", tokens[cust_key])
        )
        found_bk = next(
            (b for b in existing_bks if b.get("notes") == note_marker), None
        )
        if found_bk is not None:
            journeys[skey] = {
                "type": "BOOKING_FIXED",
                "bookingId": found_bk["id"],
                "status": found_bk.get("status"),
                "assignmentStatus": found_bk.get("assignmentStatus"),
                "lastRunAction": "REUSED_EXISTING",
            }
            reused_count += 1
            continue
        off = fixed_offs[i % len(fixed_offs)]
        org_meta = seed["organizations"][off["orgKey"]]
        prov_code = org_meta["provinceCode"].lstrip("0") or org_meta["provinceCode"]
        active_wards = _items(
            client.request(
                "GET", f"/api/v1/locations/{prov_code}/wards", tokens[cust_key]
            )
        )
        valid_ward_codes = [
            w.get("officialCode") or w.get("code")
            for w in active_wards
            if (w.get("officialCode") or w.get("code"))
        ]
        ward_code = (
            org_meta["wardCode"]
            if org_meta["wardCode"] in valid_ward_codes
            else valid_ward_codes[0]
        )
        addrs = _items(client.request("GET", "/api/v1/addresses", tokens[cust_key]))
        addr = next((a for a in addrs if a.get("locationCode") == ward_code), None)
        if addr is None:
            addr = client.request(
                "POST",
                "/api/v1/addresses",
                tokens[cust_key],
                body={
                    "label": f"Nhà riêng ({ward_code})",
                    "recipientName": seed["identities"][cust_key].get(
                        "fullName", cust_key
                    ),
                    "phoneNumber": "0909123456",
                    "addressLine": "123 Lê Lợi, Phường Bến Nghé",
                    "locationCode": ward_code,
                    "defaultShipping": True,
                },
            )["data"]
        dev = seed["devices"][f"dev_{i + 1:02d}_1"]
        start_dt = base_start + timedelta(days=i)
        end_dt = start_dt + timedelta(minutes=90)
        bk = client.request(
            "POST",
            "/api/v1/bookings",
            tokens[cust_key],
            body={
                "serviceId": off["id"],
                "deviceId": dev["id"],
                "deviceType": dev["deviceType"],
                "serviceAddressId": addr["id"],
                "preferredStart": start_dt.isoformat().replace("+00:00", "Z"),
                "preferredEnd": end_dt.isoformat().replace("+00:00", "Z"),
                "address": "123 Lê Lợi, Phường Bến Nghé",
                "notes": note_marker,
                "purpose": "MAINTENANCE",
                "clientRequestId": f"demo-v2-{skey}",
            },
        )["data"]
        journeys[skey] = {
            "type": "BOOKING_FIXED",
            "bookingId": bk["id"],
            "serviceAddressId": addr["id"],
            "status": bk.get("status"),
            "assignmentStatus": bk.get("assignmentStatus"),
            "lastRunAction": "CREATED",
        }
        created_count += 1

    manifest = _build_manifest()
    _checkpoint()
    return manifest


def main() -> int:
    seed_dir = Path(__file__).resolve().parent.parent
    seed_path = Path(
        os.environ.get(
            "SEED_RESOLVED_MANIFEST_PATH",
            str(seed_dir / "reports" / "resolved-dev-seed.json"),
        )
    )
    out_path = Path(
        os.environ.get(
            "SEED_JOURNEYS_MANIFEST_PATH",
            str(seed_dir / "reports" / "demo-journeys-manifest.json"),
        )
    )
    if not seed_path.exists():
        print(
            f"ERROR: Seed manifest not found at {seed_path}. Run seed/scripts/seed_dev.py first.",
            file=sys.stderr,
        )
        return 1
    cfg = build_target_config_from_env()
    try:
        validate_target_config(cfg)
    except DevAuthBlockedError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    seed = json.loads(seed_path.read_text(encoding="utf-8"))
    prev = (
        json.loads(out_path.read_text(encoding="utf-8")) if out_path.exists() else None
    )
    out_path.parent.mkdir(parents=True, exist_ok=True)

    def _save(data: dict[str, Any]) -> None:
        atomic_write_json(out_path, data)

    result = run_journeys(seed, cfg, prev, checkpoint_cb=_save)
    print(
        f"DEMO JOURNEYS OK ({cfg.target_env}/{cfg.auth_mode}): {json.dumps(result['summary'])}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
