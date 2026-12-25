#!/usr/bin/env python3
"""Cross-platform isolated benchmark lifecycle CLI for HomeCare API (Option 1 — Local JWKS).

Subcommands:
  preflight  Validate loopback target, HOMECARE_ENV=test, zero cloud DBs, empty FCM, local JWKS.
  prepare    Seed isolated test stack via e2e_seed.py, mint synthetic customers + addresses, top up stock.
  run        Execute k6 scenario(s) (single or --runs 3 median), capture Prometheus snapshot, verify & report.
  verify     Check isolated PostgreSQL databases for inventory, idempotency, booking & order integrity.
  cleanup    Remove synthetic k6-* records and restore inventory in postgres-test only.
  reset      Cleanup DB + flush redis-test DB /1 + purge rabbitmq-test /test queues.
  report     Generate JSON, CSV, HTML, and Markdown reports from k6 summary exports + integrity results.
"""

from __future__ import annotations

import argparse
import csv
import html as html_lib
import json
import os
import platform
import statistics
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

PERF_DIR = Path(__file__).resolve().parent
REPO_ROOT = PERF_DIR.parents[2]
sys.path.insert(0, str(PERF_DIR))
from summarize import extract_run  # noqa: E402

FORBIDDEN_CLOUD_PATTERNS = ("neon.tech", "supabase.co", "azure.com", "amazonaws.com", "rds.amazonaws")
BENCH_NAMESPACE = uuid.UUID("a1c2e3f4-5678-49ab-9cde-1234567890ab")

DEFAULT_TEST_CFG = {
    "gateway_url": "http://127.0.0.1:18081",
    "jwks_url": "http://127.0.0.1:18091",
    "prometheus_url": "http://127.0.0.1:19090",
    "pg_container": "postgres-test",
    "pg_user": "postgres_test",
    "redis_container": "redis-test",
    "redis_db": "1",
    "rabbitmq_container": "rabbitmq-test",
    "rabbitmq_vhost": "test",
    "gateway_container": "homecare-backend-test-gateway-1",
    "booking_container": "homecare-backend-test-booking-service-1",
    "commerce_container": "homecare-backend-test-commerce-service-1",
    "notification_container": "homecare-backend-test-notification-service-1",
    "provider_container": "homecare-backend-test-provider-service-1",
}


def _run(cmd: list[str], *, check: bool = True, capture: bool = True, cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        cwd=str(cwd or REPO_ROOT),
        check=check,
        capture_output=capture,
        text=True,
    )


def _http_json(url: str, *, method: str = "GET", body: dict[str, Any] | None = None, headers: dict[str, str] | None = None, timeout: int = 15) -> tuple[int, Any]:
    hdrs = {"Accept": "application/json", **(headers or {})}
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = {"raw": raw}
        return exc.code, parsed


def _inspect_container_env(container: str) -> dict[str, str]:
    proc = _run(["docker", "inspect", "--format", "{{json .Config.Env}}", container], check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"Container '{container}' not found or Docker unavailable: {proc.stderr.strip()}")
    items = json.loads(proc.stdout.strip() or "[]")
    env: dict[str, str] = {}
    for item in items:
        if "=" in item:
            k, v = item.split("=", 1)
            env[k] = v
    return env


def validate_env_map(
    container_envs: dict[str, dict[str, str]],
    *,
    allow_writes: bool,
    require_quota_disabled: bool = False,
) -> list[str]:
    """Pure validation helper (unit-testable without Docker) for runtime safety guardrails."""
    errors: list[str] = []
    for cname, env in container_envs.items():
        hc_env = env.get("HOMECARE_ENV", "")
        if allow_writes and hc_env != "test":
            errors.append(f"{cname}: HOMECARE_ENV='{hc_env}' (must be 'test' for write benchmarks)")
        for k, v in env.items():
            if "DB_URL" in k or k == "SPRING_DATASOURCE_URL":
                low = v.lower()
                for forbidden in FORBIDDEN_CLOUD_PATTERNS:
                    if forbidden in low:
                        errors.append(f"{cname}: {k} points to forbidden cloud host '{forbidden}'")
                if allow_writes and low.endswith("_db"):
                    errors.append(f"{cname}: {k} points to non-test database '{v}'")
            if k in ("FCM_CREDENTIALS_JSON", "FCM_CREDENTIALS_PATH") and allow_writes and v.strip():
                errors.append(f"{cname}: {k} must be empty during isolated write benchmarks")
            if k == "SUPABASE_JWKS_URI" and allow_writes and "supabase.co" in v.lower():
                errors.append(f"{cname}: SUPABASE_JWKS_URI points to cloud Supabase instead of local JWKS")
            if k == "VNPAY_REFUND_ENABLED" and allow_writes and v.lower() == "true":
                errors.append(f"{cname}: VNPAY_REFUND_ENABLED must be false during write benchmarks")
            if k == "COMMERCE_COD_ENABLED" and allow_writes and v.lower() != "true":
                errors.append(f"{cname}: COMMERCE_COD_ENABLED must be true for COD-only write benchmarks")
            if k == "HOMECARE_QUOTA_ENABLED" and require_quota_disabled and v.lower() == "true":
                errors.append(f"{cname}: HOMECARE_QUOTA_ENABLED=true conflicts with capacity/breakpoint benchmark")
    return errors


def _psql_scalar(pg_container: str, pg_user: str, db: str, sql: str) -> str:
    proc = _run(["docker", "exec", pg_container, "psql", "-U", pg_user, "-d", db, "-t", "-A", "-c", sql])
    return proc.stdout.strip()


def _verify_test_pg_identity(pg_container: str, pg_user: str) -> None:
    if pg_container != "postgres-test":
        raise RuntimeError(f"Refusing DB operation on non-test container '{pg_container}' (must be 'postgres-test')")
    dbs = _psql_scalar(pg_container, pg_user, "postgres", "SELECT datname FROM pg_database WHERE datname LIKE '%_test' ORDER BY 1;")
    db_list = [d.strip() for d in dbs.splitlines() if d.strip()]
    if "booking_test" not in db_list or "commerce_test" not in db_list:
        raise RuntimeError(f"Refusing DB operation: '{pg_container}' does not host booking_test & commerce_test (found: {db_list})")


def cmd_preflight(args: argparse.Namespace) -> int:
    if args.target not in ("compose", "compose-test", "k8s"):
        print(f"FAIL: unsupported target '{args.target}'", file=sys.stderr)
        return 1
    if args.allow_writes and args.target == "compose":
        print("FAIL: write benchmarks are forbidden against DEV compose (:8080); use --target compose-test or k8s", file=sys.stderr)
        return 1
    if args.target == "compose-test":
        containers = [
            DEFAULT_TEST_CFG["gateway_container"],
            DEFAULT_TEST_CFG["booking_container"],
            DEFAULT_TEST_CFG["commerce_container"],
            DEFAULT_TEST_CFG["notification_container"],
            DEFAULT_TEST_CFG["provider_container"],
        ]
        envs = {c: _inspect_container_env(c) for c in containers}
        errors = validate_env_map(
            envs,
            allow_writes=args.allow_writes,
            require_quota_disabled=args.require_quota_disabled,
        )
        if errors:
            for e in errors:
                print(f"FAIL: {e}", file=sys.stderr)
            return 1
        # Verify loopback Gateway & local JWKS reachability
        status, _ = _http_json(f"{DEFAULT_TEST_CFG['gateway_url']}/api/v1/service-categories")
        if status != 200:
            print(f"FAIL: isolated gateway {DEFAULT_TEST_CFG['gateway_url']} returned HTTP {status}", file=sys.stderr)
            return 1
        if args.allow_writes:
            j_status, _ = _http_json(f"{DEFAULT_TEST_CFG['jwks_url']}/health")
            if j_status != 200:
                print(f"FAIL: local JWKS {DEFAULT_TEST_CFG['jwks_url']}/health returned HTTP {j_status}", file=sys.stderr)
                return 1
    print(f"PASS: preflight verified target={args.target} allow_writes={args.allow_writes}")
    return 0


def _mint_customer_token(jwks_url: str, idx: int) -> tuple[str, str, str]:
    key = f"k6-bench-customer-{idx:02d}"
    sub = str(uuid.uuid5(BENCH_NAMESPACE, key))
    email = f"{key}@homecare.test"
    status, data = _http_json(
        f"{jwks_url}/e2e/token",
        method="POST",
        body={
            "sub": sub,
            "email": email,
            "roles": ["CUSTOMER"],
            "user_status": "ACTIVE",
            "full_name": f"K6 Bench Customer {idx:02d}",
            "expires_in": 14400,
        },
    )
    if status != 200 or not data.get("access_token"):
        raise RuntimeError(f"Failed to mint local JWKS token for {key}: HTTP {status} {data}")
    return sub, email, data["access_token"]


def _resolve_active_ward_code(gateway_url: str, token: str, province_code: str = "79") -> str:
    status, data = _http_json(f"{gateway_url}/api/v1/locations/{province_code}/wards", headers={"Authorization": f"Bearer {token}"})
    wards = (data or {}).get("data") or []
    if isinstance(wards, dict):
        wards = wards.get("items") or []
    if status == 200 and wards:
        for w in wards:
            code = w.get("officialCode") or w.get("code")
            if code == "26734":
                return str(code)
        first_code = wards[0].get("officialCode") or wards[0].get("code")
        if first_code:
            return str(first_code)
    return "26734"


def _ensure_customer_address(gateway_url: str, token: str, idx: int, ward_code: str) -> tuple[str, str]:
    headers = {"Authorization": f"Bearer {token}"}
    status, data = _http_json(f"{gateway_url}/api/v1/addresses", headers=headers)
    items = (data or {}).get("data") or []
    if status == 200 and isinstance(items, list) and items:
        first = items[0]
        return first["id"], first.get("formattedAddress") or first.get("addressLine") or "Ho Chi Minh City"
    payload = {
        "label": f"Bench Home {idx:02d}",
        "recipientName": f"K6 Customer {idx:02d}",
        "phoneNumber": f"090100{idx:04d}",
        "addressLine": f"{100 + idx} Le Loi, Q1",
        "locationCode": ward_code,
        "defaultShipping": True,
    }
    c_status, c_data = _http_json(f"{gateway_url}/api/v1/addresses", method="POST", body=payload, headers=headers)
    if c_status not in (200, 201) or not (c_data or {}).get("data", {}).get("id"):
        raise RuntimeError(f"Failed to create address for customer {idx}: HTTP {c_status} {c_data}")
    addr = c_data["data"]
    return addr["id"], addr.get("formattedAddress") or payload["addressLine"]


def cmd_prepare(args: argparse.Namespace) -> int:
    gw = DEFAULT_TEST_CFG["gateway_url"]
    jwks = DEFAULT_TEST_CFG["jwks_url"]
    pg = DEFAULT_TEST_CFG["pg_container"]
    pg_user = DEFAULT_TEST_CFG["pg_user"]
    _verify_test_pg_identity(pg, pg_user)

    if not args.skip_seed:
        seed_script = REPO_ROOT / "e2e" / "scripts" / "e2e_seed.py"
        out_manifest = PERF_DIR / "reports" / "e2e-seed-manifest.local.json"
        out_manifest.parent.mkdir(parents=True, exist_ok=True)
        print("Running idempotent e2e_seed.py against isolated test gateway...")
        seed_env = {
            **os.environ,
            "E2E_GATEWAY_URL": gw,
            "E2E_JWKS_URL": jwks,
            "E2E_RESOLVED_SEED_PATH": str(out_manifest),
        }
        subprocess.run([sys.executable, str(seed_script)], cwd=str(REPO_ROOT), env=seed_env, check=True)

    # Top up test product inventory so sustained POST /orders never hits false OUT_OF_STOCK
    _psql_scalar(
        pg,
        pg_user,
        "commerce_test",
        f"UPDATE inventories SET available_qty = {int(args.stock)}, reserved_qty = 0;",
    )
    # Snapshot pristine schedule_windows once so reset restores un-split shift windows cleanly
    _psql_scalar(
        pg,
        pg_user,
        "provider_test",
        """
        CREATE TABLE IF NOT EXISTS _bench_schedule_windows_baseline AS TABLE schedule_windows;
        """,
    )

    # Query live catalog entities through Gateway
    _, cat_res = _http_json(f"{gw}/api/v1/service-categories")
    _, svc_res = _http_json(f"{gw}/api/v1/services?size=50")
    _, prod_res = _http_json(f"{gw}/api/v1/products?size=50")
    _, prov_res = _http_json(f"{gw}/api/v1/providers?size=50")

    categories = [{"code": c["code"], "name": c.get("name", "")} for c in ((cat_res or {}).get("data") or [])]
    svc_items = ((svc_res or {}).get("data") or {}).get("items") or []
    manifest_path = PERF_DIR / "reports" / "e2e-seed-manifest.local.json"
    seeded_service_ids: set[str] = set()
    if manifest_path.is_file():
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            for v in (manifest.get("serviceOfferings") or {}).values():
                if isinstance(v, dict) and v.get("id"):
                    seeded_service_ids.add(str(v["id"]))
        except Exception:
            seeded_service_ids = set()
    filtered_svcs = [s for s in svc_items if not seeded_service_ids or str(s.get("id")) in seeded_service_ids]
    services = [
        {"id": s["id"], "providerId": s.get("providerId"), "name": s.get("name", ""), "priceType": s.get("priceType", "FIXED")}
        for s in (filtered_svcs or svc_items)
    ]
    prod_items = ((prod_res or {}).get("data") or {}).get("items") or []
    products = [{"id": p["id"], "merchantId": p.get("merchantId"), "name": p.get("name", "")} for p in prod_items]
    prov_items = ((prov_res or {}).get("data") or {}).get("items") or []
    providers = [{"id": p["id"], "name": p.get("name", "")} for p in prov_items]

    if not services or not products:
        raise RuntimeError(f"Prepared catalog is empty (services={len(services)}, products={len(products)})")

    customers = []
    ward_code: str | None = None
    for i in range(1, int(args.customers) + 1):
        sub, email, token = _mint_customer_token(jwks, i)
        if ward_code is None:
            ward_code = _resolve_active_ward_code(gw, token)
        addr_id, formatted = _ensure_customer_address(gw, token, i, ward_code)
        customers.append({
            "sub": sub,
            "email": email,
            "token": token,
            "addressId": addr_id,
            "formattedAddress": formatted,
        })

    fixtures = {
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "environment": "test",
        "dataset": {
            "customers": len(customers),
            "services": len(services),
            "products": len(products),
            "providers": len(providers),
            "categories": len(categories),
            "stockPerProduct": int(args.stock),
        },
        "customers": customers,
        "services": services,
        "products": products,
        "providers": providers,
        "categories": categories,
    }
    out_path = Path(args.output)
    out_path.write_text(json.dumps(fixtures, indent=2), encoding="utf-8")
    print(f"PASS: prepared {out_path} ({fixtures['dataset']})")
    return 0


def run_integrity_checks(pg_container: str, pg_user: str) -> dict[str, Any]:
    _verify_test_pg_identity(pg_container, pg_user)
    checks = {
        "negative_inventory": int(
            _psql_scalar(pg_container, pg_user, "commerce_test", "SELECT count(*) FROM inventories WHERE available_qty < 0 OR reserved_qty < 0;")
        ),
        "invalid_reservation_qty": int(
            _psql_scalar(pg_container, pg_user, "commerce_test", "SELECT count(*) FROM inventory_reservation WHERE quantity <= 0;")
        ),
        "duplicate_orders_idempotency": int(
            _psql_scalar(
                pg_container,
                pg_user,
                "commerce_test",
                "SELECT count(*) FROM (SELECT buyer_profile_id, idempotency_key FROM orders WHERE idempotency_key IS NOT NULL GROUP BY 1,2 HAVING count(*) > 1) t;",
            )
        ),
        "non_cod_bench_orders": int(
            _psql_scalar(
                pg_container,
                pg_user,
                "commerce_test",
                "SELECT count(*) FROM orders WHERE idempotency_key LIKE 'k6-%' AND COALESCE(payment_method,'') <> 'COD';",
            )
        ),
        "duplicate_bookings_client_req": int(
            _psql_scalar(
                pg_container,
                pg_user,
                "booking_test",
                "SELECT count(*) FROM (SELECT requester_profile_id, client_request_id FROM bookings WHERE client_request_id IS NOT NULL GROUP BY 1,2 HAVING count(*) > 1) t;",
            )
        ),
        "invalid_booking_rows": int(
            _psql_scalar(
                pg_container,
                pg_user,
                "booking_test",
                "SELECT count(*) FROM bookings WHERE status IS NULL OR status = '' OR quoted_price < 0;",
            )
        ),
    }
    totals = {
        "bench_bookings_persisted": int(
            _psql_scalar(pg_container, pg_user, "booking_test", "SELECT count(*) FROM bookings WHERE notes LIKE 'k6-bench-%';")
        ),
        "bench_orders_persisted": int(
            _psql_scalar(pg_container, pg_user, "commerce_test", "SELECT count(*) FROM orders WHERE idempotency_key LIKE 'k6-%';")
        ),
    }
    passed = all(v == 0 for v in checks.values())
    return {"passed": passed, "violations": checks, "persisted": totals}


def cmd_verify(args: argparse.Namespace) -> int:
    result = run_integrity_checks(DEFAULT_TEST_CFG["pg_container"], DEFAULT_TEST_CFG["pg_user"])
    print(json.dumps(result, indent=2))
    return 0 if result["passed"] else 1


def _cleanup_db(pg_container: str, pg_user: str, stock: int = 100000) -> None:
    _verify_test_pg_identity(pg_container, pg_user)
    bench_booking_ids = [
        line.strip()
        for line in _psql_scalar(
            pg_container,
            pg_user,
            "booking_test",
            "SELECT id::text FROM bookings WHERE notes LIKE 'k6-bench-%';",
        ).splitlines()
        if line.strip()
    ]
    if bench_booking_ids:
        in_list = ",".join(f"'{bid}'::uuid" for bid in bench_booking_ids)
        _psql_scalar(
            pg_container,
            pg_user,
            "provider_test",
            f"""
            DELETE FROM technician_allocations WHERE booking_id IN ({in_list});
            DELETE FROM provider_allocation_operations WHERE booking_id IN ({in_list});
            """,
        )
    _psql_scalar(
        pg_container,
        pg_user,
        "provider_test",
        """
        DO $$
        BEGIN
            IF to_regclass('public._bench_schedule_windows_baseline') IS NOT NULL THEN
                TRUNCATE TABLE schedule_windows;
                INSERT INTO schedule_windows SELECT * FROM _bench_schedule_windows_baseline;
            END IF;
        END $$;
        UPDATE technicians t
        SET active_allocations = (
            SELECT count(*) FROM technician_allocations ta
            WHERE ta.technician_id = t.id AND ta.status IN ('RESERVED', 'COMMITTED', 'OFFERED')
        );
        """,
    )
    _psql_scalar(
        pg_container,
        pg_user,
        "booking_test",
        """
        DELETE FROM booking_payments WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM warranty_commitment_snapshots WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM warranty_activation_snapshots WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM warranty_claims WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%')
            OR rework_booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM booking_parts_usage WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM booking_parts_requests WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM disputes WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM booking_history WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM booking_assignment_attempts WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM booking_allocation_saga WHERE booking_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM booking_outbox_events WHERE aggregate_id IN (SELECT id FROM bookings WHERE notes LIKE 'k6-bench-%');
        DELETE FROM bookings WHERE notes LIKE 'k6-bench-%';
        """,
    )
    _psql_scalar(
        pg_container,
        pg_user,
        "commerce_test",
        f"""
        DELETE FROM order_component_snapshots WHERE order_id IN (SELECT id FROM orders WHERE idempotency_key LIKE 'k6-%');
        DELETE FROM inventory_reservation WHERE order_id IN (SELECT id FROM orders WHERE idempotency_key LIKE 'k6-%');
        DELETE FROM payment_attempts WHERE order_id IN (SELECT id FROM orders WHERE idempotency_key LIKE 'k6-%');
        DELETE FROM order_lines WHERE order_id IN (SELECT id FROM orders WHERE idempotency_key LIKE 'k6-%');
        DELETE FROM commerce_outbox_events WHERE aggregate_id IN (SELECT id FROM orders WHERE idempotency_key LIKE 'k6-%');
        DELETE FROM orders WHERE idempotency_key LIKE 'k6-%';
        UPDATE inventories SET available_qty = {int(stock)}, reserved_qty = 0;
        """,
    )


def cmd_cleanup(args: argparse.Namespace) -> int:
    _cleanup_db(DEFAULT_TEST_CFG["pg_container"], DEFAULT_TEST_CFG["pg_user"], stock=int(args.stock))
    print("PASS: cleaned synthetic k6-* bookings, orders, reservations, outbox rows, and restored inventory in postgres-test")
    return 0


def cmd_reset(args: argparse.Namespace) -> int:
    _cleanup_db(DEFAULT_TEST_CFG["pg_container"], DEFAULT_TEST_CFG["pg_user"], stock=int(args.stock))
    # Flush isolated Redis DB /1
    _run(["docker", "exec", DEFAULT_TEST_CFG["redis_container"], "redis-cli", "-n", DEFAULT_TEST_CFG["redis_db"], "FLUSHDB"], check=False)
    # Purge isolated RabbitMQ /test queues (best effort)
    q_proc = _run(
        ["docker", "exec", DEFAULT_TEST_CFG["rabbitmq_container"], "rabbitmqctl", "list_queues", "-p", DEFAULT_TEST_CFG["rabbitmq_vhost"], "-q", "name"],
        check=False,
    )
    if q_proc.returncode == 0:
        for q in [line.strip() for line in q_proc.stdout.splitlines() if line.strip()]:
            _run(
                ["docker", "exec", DEFAULT_TEST_CFG["rabbitmq_container"], "rabbitmqctl", "purge_queue", "-p", DEFAULT_TEST_CFG["rabbitmq_vhost"], q],
                check=False,
            )
    print("PASS: reset isolated postgres-test, redis-test DB /1, and rabbitmq-test /test queues")
    return 0


def _collect_machine_specs() -> dict[str, Any]:
    sha = _run(["git", "rev-parse", "--short", "HEAD"], check=False).stdout.strip() or "unknown"
    mem_gb = None
    try:
        with open("/proc/meminfo", encoding="utf-8") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    mem_gb = round(int(line.split()[1]) / (1024 * 1024), 2)
                    break
    except OSError:
        pass
    return {
        "gitSha": sha,
        "platform": platform.platform(),
        "cpuCount": os.cpu_count(),
        "memoryGiB": mem_gb,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
    }


def _query_prom_scalar(prom_url: str, expr: str) -> float | None:
    try:
        q = urllib.parse.urlencode({"query": expr})
        status, data = _http_json(f"{prom_url}/api/v1/query?{q}", timeout=5)
        if status == 200 and data.get("data", {}).get("result"):
            return round(float(data["data"]["result"][0]["value"][1]), 4)
    except Exception:
        pass
    return None


def _collect_prom_snapshot(prom_url: str) -> dict[str, Any]:
    hits = _query_prom_scalar(prom_url, 'sum(homecare_category_cache_total{outcome="hit"})') or 0.0
    misses = _query_prom_scalar(prom_url, 'sum(homecare_category_cache_total{outcome="miss"})') or 0.0
    hit_ratio = round(hits / (hits + misses), 4) if (hits + misses) > 0 else None
    return {
        "redisCacheHitRatio": hit_ratio,
        "hikariActiveConns": _query_prom_scalar(prom_url, "sum(hikaricp_connections_active)"),
        "rabbitmqReadyMessages": _query_prom_scalar(prom_url, "sum(rabbitmq_queue_messages_ready)"),
        "pgActiveLocks": _query_prom_scalar(prom_url, "sum(pg_locks_count)"),
    }


def build_report_bundle(
    out_dir: Path,
    *,
    scenario: str,
    target: str,
    run_files: list[Path],
    integrity: dict[str, Any] | None = None,
    prom_snapshot: dict[str, Any] | None = None,
    env_summary: dict[str, Any] | None = None,
) -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    runs = [extract_run(p) for p in run_files]
    keys = [
        "rps",
        "reqs",
        "p50_ms",
        "p95_ms",
        "p99_ms",
        "max_ms",
        "failure_ratio",
        "check_ratio",
        "dropped_iterations",
        "read_reqs",
        "write_reqs",
        "bookings_created",
        "orders_created",
        "infra_error_ratio",
        "business_rejection_ratio",
        "rate_limited_ratio",
    ]
    median = {k: round(float(statistics.median([r[k] for r in runs])), 4) for k in keys}
    bundle = {
        "scenario": scenario,
        "target": target,
        "runCount": len(runs),
        "machine": _collect_machine_specs(),
        "environment": env_summary or {},
        "median": median,
        "runs": runs,
        "prometheus": prom_snapshot or {},
        "integrity": integrity or {"passed": None},
    }

    (out_dir / "summary.json").write_text(json.dumps(bundle, indent=2), encoding="utf-8")

    with (out_dir / "summary.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(["run", *keys])
        for idx, r in enumerate(runs, 1):
            writer.writerow([f"run-{idx}", *[r[k] for k in keys]])
        writer.writerow(["median", *[median[k] for k in keys]])

    md_lines = [
        f"# HomeCare Benchmark Report — `{scenario}` ({target})",
        "",
        f"- **Git SHA:** `{bundle['machine']['gitSha']}`",
        f"- **Machine:** `{bundle['machine']['cpuCount']} vCPU`, `{bundle['machine']['memoryGiB']} GiB RAM`",
        f"- **Runs:** `{len(runs)}`",
        f"- **Data Integrity:** `{'PASS' if (integrity or {}).get('passed') else 'FAIL/N/A'}`",
        "",
        "## Median Results (`{phase:measure}`)",
        "",
        "| Metric | Median |",
        "| --- | ---: |",
        f"| Measured Requests | {int(median['reqs'])} |",
        f"| Achieved RPS | {median['rps']:.2f} |",
        f"| Read / Write Reqs | {int(median['read_reqs'])} / {int(median['write_reqs'])} |",
        f"| Bookings Created / Orders Created | {int(median['bookings_created'])} / {int(median['orders_created'])} |",
        f"| P50 / P95 / P99 / Max (ms) | {median['p50_ms']:.2f} / {median['p95_ms']:.2f} / {median['p99_ms']:.2f} / {median['max_ms']:.2f} |",
        f"| HTTP Error / Infra Error / Biz Reject / 429 | {median['failure_ratio']*100:.2f}% / {median['infra_error_ratio']*100:.2f}% / {median['business_rejection_ratio']*100:.2f}% / {median['rate_limited_ratio']*100:.2f}% |",
        f"| Dropped Iterations | {int(median['dropped_iterations'])} |",
    ]
    md_text = "\n".join(md_lines) + "\n"
    (out_dir / "report.md").write_text(md_text, encoding="utf-8")

    html_doc = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>HomeCare Benchmark — {html_lib.escape(scenario)}</title>
<style>body{{font-family:system-ui,sans-serif;max-width:960px;margin:2rem auto;padding:0 1rem}}table{{border-collapse:collapse;width:100%}}th,td{{border:1px solid #ddd;padding:8px;text-align:right}}th:first-child,td:first-child{{text-align:left}}</style>
</head><body><h1>HomeCare Benchmark — {html_lib.escape(scenario)} ({html_lib.escape(target)})</h1>
<p>Git SHA: <code>{html_lib.escape(str(bundle['machine']['gitSha']))}</code> | Runs: {len(runs)} | Integrity: <strong>{'PASS' if (integrity or {}).get('passed') else 'FAIL/N/A'}</strong></p>
<table><thead><tr><th>Run</th><th>Reqs</th><th>RPS</th><th>P50 ms</th><th>P95 ms</th><th>P99 ms</th><th>Bookings</th><th>Orders</th><th>Fail %</th><th>Dropped</th></tr></thead><tbody>
"""
    for idx, r in enumerate(runs, 1):
        html_doc += f"<tr><td>run-{idx}</td><td>{r['reqs']}</td><td>{r['rps']:.2f}</td><td>{r['p50_ms']:.2f}</td><td>{r['p95_ms']:.2f}</td><td>{r['p99_ms']:.2f}</td><td>{r['bookings_created']}</td><td>{r['orders_created']}</td><td>{r['failure_ratio']*100:.2f}%</td><td>{r['dropped_iterations']}</td></tr>\n"
    html_doc += f"<tr><th>median</th><th>{int(median['reqs'])}</th><th>{median['rps']:.2f}</th><th>{median['p50_ms']:.2f}</th><th>{median['p95_ms']:.2f}</th><th>{median['p99_ms']:.2f}</th><th>{int(median['bookings_created'])}</th><th>{int(median['orders_created'])}</th><th>{median['failure_ratio']*100:.2f}%</th><th>{int(median['dropped_iterations'])}</th></tr>\n"
    html_doc += "</tbody></table></body></html>\n"
    (out_dir / "report.html").write_text(html_doc, encoding="utf-8")
    return bundle


def cmd_report(args: argparse.Namespace) -> int:
    run_files = [Path(p) for p in args.files]
    out_dir = Path(args.out_dir)
    bundle = build_report_bundle(out_dir, scenario=args.scenario, target=args.target, run_files=run_files)
    print(f"PASS: wrote summary.json, summary.csv, report.md, report.html in {out_dir} (median p95={bundle['median']['p95_ms']}ms)")
    return 0


def cmd_run(args: argparse.Namespace) -> int:
    is_write = args.scenario in ("mixed_rw", "breakpoint_rw", "booking", "commerce")
    pf_args = argparse.Namespace(target=args.target, allow_writes=is_write, require_quota_disabled=not args.allow_quota)
    if cmd_preflight(pf_args) != 0:
        return 1

    run_id = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6]
    out_dir = PERF_DIR / "reports" / f"{args.target}-{args.scenario}-{run_id}"
    out_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(out_dir, 0o777)
    except OSError:
        pass
    run_files: list[Path] = []
    integrity: dict[str, Any] | None = None

    for idx in range(1, int(args.runs) + 1):
        if is_write and args.reset_between_runs and args.target == "compose-test":
            cmd_reset(argparse.Namespace(stock=100000))
        summary_file = out_dir / f"run-{idx}.json"
        env_args = [
            "-e", f"HC_CASE={args.scenario}",
            "-e", f"HC_TARGET={args.target}",
            "-e", f"HC_RUN={run_id}-r{idx}",
            "-e", f"HC_WRITES={'local-only' if is_write else 'disabled'}",
        ]
        if args.rate:
            env_args += ["-e", f"HC_RATE={args.rate}"]
        if args.duration:
            env_args += ["-e", f"HC_DURATION={args.duration}"]
        if args.warmup:
            env_args += ["-e", f"HC_WARMUP={args.warmup}"]

        print(f"=== Running {args.scenario} ({idx}/{args.runs}) against {args.target} ===")
        if args.use_docker_k6:
            net_flag = "--network=host"
            cmd = [
                "docker", "run", "--rm", net_flag,
                "-v", f"{PERF_DIR}:/perf:ro",
                "-v", f"{out_dir}:/out",
                *env_args,
                "grafana/k6:latest", "run", "--no-color", "--quiet",
                "--summary-export", f"/out/run-{idx}.json",
                "/perf/run.js",
            ]
        else:
            cmd = ["k6", "run", "--no-color", "--quiet", "--summary-export", str(summary_file), str(PERF_DIR / "run.js")]
        proc = _run(cmd, check=False, capture=False)
        if not summary_file.exists():
            print(f"FAIL: k6 did not emit {summary_file} (rc={proc.returncode})", file=sys.stderr)
            return proc.returncode or 1
        run_files.append(summary_file)
        if is_write and args.target == "compose-test":
            integrity = run_integrity_checks(DEFAULT_TEST_CFG["pg_container"], DEFAULT_TEST_CFG["pg_user"])
            if not integrity["passed"]:
                print(f"FAIL: data integrity violation after run-{idx}: {integrity}", file=sys.stderr)
                return 1

    prom = _collect_prom_snapshot(DEFAULT_TEST_CFG["prometheus_url"]) if args.target == "compose-test" else {}
    bundle = build_report_bundle(out_dir, scenario=args.scenario, target=args.target, run_files=run_files, integrity=integrity, prom_snapshot=prom)
    print(f"PASS: benchmark complete -> {out_dir}/report.md (median RPS={bundle['median']['rps']:.2f}, P95={bundle['median']['p95_ms']:.2f}ms)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="HomeCare isolated benchmark lifecycle CLI")
    sub = parser.add_subparsers(dest="command", required=True)

    p_pf = sub.add_parser("preflight")
    p_pf.add_argument("--target", default="compose-test", choices=["compose", "compose-test", "k8s"])
    p_pf.add_argument("--allow-writes", action="store_true")
    p_pf.add_argument("--require-quota-disabled", action="store_true")
    p_pf.set_defaults(func=cmd_preflight)

    p_prep = sub.add_parser("prepare")
    p_prep.add_argument("--customers", type=int, default=12)
    p_prep.add_argument("--stock", type=int, default=100000)
    p_prep.add_argument("--skip-seed", action="store_true")
    p_prep.add_argument("--output", default=str(PERF_DIR / "fixtures.local.json"))
    p_prep.set_defaults(func=cmd_prepare)

    p_ver = sub.add_parser("verify")
    p_ver.set_defaults(func=cmd_verify)

    p_cln = sub.add_parser("cleanup")
    p_cln.add_argument("--stock", type=int, default=100000)
    p_cln.set_defaults(func=cmd_cleanup)

    p_rst = sub.add_parser("reset")
    p_rst.add_argument("--stock", type=int, default=100000)
    p_rst.set_defaults(func=cmd_reset)

    p_rep = sub.add_parser("report")
    p_rep.add_argument("--scenario", required=True)
    p_rep.add_argument("--target", default="compose-test")
    p_rep.add_argument("--out-dir", required=True)
    p_rep.add_argument("files", nargs="+")
    p_rep.set_defaults(func=cmd_report)

    p_run = sub.add_parser("run")
    p_run.add_argument("--scenario", required=True)
    p_run.add_argument("--target", default="compose-test", choices=["compose", "compose-test", "k8s"])
    p_run.add_argument("--runs", type=int, default=1)
    p_run.add_argument("--rate", type=int, default=None)
    p_run.add_argument("--duration", default=None)
    p_run.add_argument("--warmup", default=None)
    p_run.add_argument("--reset-between-runs", action="store_true")
    p_run.add_argument("--allow-quota", action="store_true")
    p_run.add_argument("--use-docker-k6", action="store_true", default=True)
    p_run.set_defaults(func=cmd_run)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
