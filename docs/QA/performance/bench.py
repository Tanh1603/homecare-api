#!/usr/bin/env python3
"""Cross-platform isolated benchmark lifecycle CLI for HomeCare API (Option 1 — Local JWKS).

Subcommands:
  preflight  Allowlist-validate isolated Compose-test or K8s runtime config before writes.
  prepare    Seed isolated test stack via e2e_seed.py, mint synthetic customers + addresses, top up stock.
  run        Execute k6 scenario(s) with verified reset, per-run reconciliation, threshold propagation & 4-format reports.
  verify     Reconcile isolated PostgreSQL databases against expected k6 write counts and invariant checks.
  cleanup    Remove synthetic k6-* records and restore inventory/schedule windows in verified postgres-test only.
  reset      Cleanup DB + flush redis-test DB /1 + purge rabbitmq-test vhost test + verify clean baseline.
  report     Generate JSON, CSV, HTML, and Markdown reports from k6 summary exports + per-run verdicts.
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

PINNED_K6_IMAGE = "grafana/k6:2.4.0"
BENCH_NAMESPACE = uuid.UUID("a1c2e3f4-5678-49ab-9cde-1234567890ab")
BREAKPOINT_SCENARIOS = frozenset({"breakpoint", "breakpoint_rw"})
WRITE_SCENARIOS = frozenset({"mixed_rw", "breakpoint_rw", "booking", "commerce"})

APPROVED_COMPOSE_APP_PROJECT = "homecare-backend-test"
APPROVED_COMPOSE_INFRA_PROJECT = "homecare-infra-test"
APPROVED_TEST_PG_HOSTS = frozenset({"postgres", "postgres-test", "127.0.0.1", "localhost"})
APPROVED_TEST_REDIS_HOSTS = frozenset({"redis", "redis-test", "127.0.0.1", "localhost"})
APPROVED_TEST_RMQ_HOSTS = frozenset({"rabbitmq", "rabbitmq-test", "127.0.0.1", "localhost"})
APPROVED_LOCAL_JWKS_HOSTS = frozenset({"e2e-jwks", "e2e-jwks-test", "auth", "auth.homecare-infra.svc.cluster.local", "127.0.0.1", "localhost"})
APPROVED_K8S_PG_HOSTS = frozenset({"postgres", "postgres.homecare-infra.svc.cluster.local"})
APPROVED_K8S_REDIS_HOSTS = frozenset({"redis", "redis.homecare-infra.svc.cluster.local"})
APPROVED_K8S_RMQ_HOSTS = frozenset({"rabbitmq", "rabbitmq.homecare-infra.svc.cluster.local"})

COMPOSE_TEST_SERVICE_DBS = {
    "homecare-backend-test-booking-service-1": "booking_test",
    "homecare-backend-test-commerce-service-1": "commerce_test",
    "homecare-backend-test-provider-service-1": "provider_test",
    "homecare-backend-test-household-service-1": "household_test",
    "homecare-backend-test-notification-service-1": "notification_test",
    "homecare-backend-test-review-service-1": "review_test",
    "homecare-backend-test-media-service-1": "media_test",
}

COMPOSE_TEST_REQUIRED_CONTAINERS = (
    "homecare-backend-test-gateway-1",
    *COMPOSE_TEST_SERVICE_DBS.keys(),
)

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
}


def _run(
    cmd: list[str],
    *,
    check: bool = True,
    capture: bool = True,
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        cwd=str(cwd or REPO_ROOT),
        env=env,
        check=check,
        capture_output=capture,
        text=True,
    )


def _http_json(
    url: str,
    *,
    method: str = "GET",
    body: dict[str, Any] | None = None,
    headers: dict[str, str] | None = None,
    timeout: int = 15,
) -> tuple[int, Any]:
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


def parse_jdbc_url(url: str) -> tuple[str | None, str | None]:
    """Parse JDBC PostgreSQL URL cleanly, ignoring query parameters (?sslmode=..., etc.)."""
    raw = (url or "").strip()
    if not raw:
        return None, None
    normalized = raw[5:] if raw.lower().startswith("jdbc:") else raw
    parsed = urllib.parse.urlsplit(normalized)
    host = parsed.hostname.lower() if parsed.hostname else None
    db = parsed.path.lstrip("/").split("/")[0] if parsed.path else None
    return host, (db or None)


def _parse_generic_url(url: str) -> tuple[str | None, str | None]:
    raw = (url or "").strip()
    if not raw:
        return None, None
    parsed = urllib.parse.urlsplit(raw)
    host = parsed.hostname.lower() if parsed.hostname else None
    path = parsed.path.lstrip("/") if parsed.path else ""
    return host, path


def _inspect_container_meta(container: str) -> dict[str, Any]:
    proc = _run(["docker", "inspect", container], check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"Container '{container}' not found or Docker unavailable: {proc.stderr.strip()}")
    arr = json.loads(proc.stdout.strip() or "[]")
    if not arr:
        raise RuntimeError(f"Container '{container}' inspect returned empty payload")
    cfg = arr[0].get("Config") or {}
    env: dict[str, str] = {}
    for item in cfg.get("Env") or []:
        if "=" in item:
            k, v = item.split("=", 1)
            env[k] = v
    return {
        "name": (arr[0].get("Name") or "").lstrip("/"),
        "labels": cfg.get("Labels") or {},
        "env": env,
    }


def validate_compose_test_runtime(
    container_meta: dict[str, dict[str, Any]],
    *,
    allow_writes: bool,
    require_quota_disabled: bool = False,
) -> list[str]:
    """Explicit allowlist validation for isolated compose-test runtime (fail-closed)."""
    errors: list[str] = []
    for req_name in COMPOSE_TEST_REQUIRED_CONTAINERS:
        if req_name not in container_meta:
            errors.append(f"Missing required container '{req_name}' in runtime inspection")
            continue
        meta = container_meta[req_name]
        labels = meta.get("labels") or {}
        env = meta.get("env") or {}

        project = labels.get("com.docker.compose.project", "")
        if project != APPROVED_COMPOSE_APP_PROJECT:
            errors.append(f"{req_name}: com.docker.compose.project='{project}' (expected '{APPROVED_COMPOSE_APP_PROJECT}')")

        hc_env = env.get("HOMECARE_ENV", "")
        if hc_env != "test":
            errors.append(f"{req_name}: HOMECARE_ENV='{hc_env}' (must be 'test')")

        # Validate JWKS URI on every container that declares it (and require on gateway)
        jwks_uri = env.get("SUPABASE_JWKS_URI", "")
        if req_name.endswith("-gateway-1") or jwks_uri:
            jwks_host, _ = _parse_generic_url(jwks_uri)
            if jwks_host not in APPROVED_LOCAL_JWKS_HOSTS:
                errors.append(f"{req_name}: SUPABASE_JWKS_URI host '{jwks_host}' not in approved local JWKS hosts")

        # Validate Redis URL (host + DB index 1)
        redis_url = env.get("REDIS_URL", "")
        if not redis_url:
            errors.append(f"{req_name}: missing required REDIS_URL")
        else:
            r_host, r_db = _parse_generic_url(redis_url)
            if r_host not in APPROVED_TEST_REDIS_HOSTS or r_db != DEFAULT_TEST_CFG["redis_db"]:
                errors.append(f"{req_name}: REDIS_URL '{redis_url}' must target approved test Redis DB /{DEFAULT_TEST_CFG['redis_db']}")

        # Validate RabbitMQ URL (non-gateway services)
        if not req_name.endswith("-gateway-1"):
            rmq_url = env.get("RABBITMQ_URL", "")
            if not rmq_url:
                errors.append(f"{req_name}: missing required RABBITMQ_URL")
            else:
                mq_host, mq_vhost = _parse_generic_url(rmq_url)
                if mq_host not in APPROVED_TEST_RMQ_HOSTS or mq_vhost != DEFAULT_TEST_CFG["rabbitmq_vhost"]:
                    errors.append(f"{req_name}: RABBITMQ_URL host='{mq_host}' vhost='{mq_vhost}' must target approved test RabbitMQ vhost '{DEFAULT_TEST_CFG['rabbitmq_vhost']}'")

        # Validate PostgreSQL JDBC URL (exact host + exact per-service database name)
        expected_db = COMPOSE_TEST_SERVICE_DBS.get(req_name)
        if expected_db:
            db_url = env.get("SPRING_DATASOURCE_URL") or env.get("DB_URL") or ""
            if not db_url:
                errors.append(f"{req_name}: missing required SPRING_DATASOURCE_URL/DB_URL")
            else:
                pg_host, pg_db = parse_jdbc_url(db_url)
                if pg_host not in APPROVED_TEST_PG_HOSTS:
                    errors.append(f"{req_name}: database host '{pg_host}' is not in approved disposable test hosts")
                if pg_db != expected_db:
                    errors.append(f"{req_name}: database name '{pg_db}' does not match expected '{expected_db}'")

        # Service-specific side-effect guards
        if req_name.endswith("-notification-service-1"):
            if env.get("FCM_CREDENTIALS_JSON", "").strip() or env.get("FCM_CREDENTIALS_PATH", "").strip():
                errors.append(f"{req_name}: FCM credentials must be empty in isolated benchmark stack")
        if req_name.endswith("-commerce-service-1") and allow_writes:
            if env.get("VNPAY_REFUND_ENABLED", "").lower() != "false":
                errors.append(f"{req_name}: VNPAY_REFUND_ENABLED must be 'false' for write benchmarks")
            if env.get("COMMERCE_COD_ENABLED", "").lower() != "true":
                errors.append(f"{req_name}: COMMERCE_COD_ENABLED must be 'true' for COD-only write benchmarks")
        if req_name.endswith("-gateway-1") and require_quota_disabled:
            if env.get("HOMECARE_QUOTA_ENABLED", "").lower() == "true":
                errors.append(f"{req_name}: HOMECARE_QUOTA_ENABLED=true conflicts with capacity/breakpoint benchmark")

    return errors


def validate_k8s_deployments(
    deployments_payload: dict[str, Any],
    *,
    allow_writes: bool,
    require_quota_disabled: bool = False,
) -> list[str]:
    """Equivalent fail-closed allowlist validation for isolated Kubernetes (k3d-homecare) write benchmarks."""
    errors: list[str] = []
    items = deployments_payload.get("items") or []
    if not items:
        return ["No deployments found in isolated k3d-homecare namespace 'homecare'"]

    seen: set[str] = set()
    for dep in items:
        meta = dep.get("metadata") or {}
        name = meta.get("name", "unknown")
        ns = meta.get("namespace", "")
        seen.add(name)
        if ns != "homecare":
            errors.append(f"k8s/{name}: namespace '{ns}' must be 'homecare'")
        containers = ((dep.get("spec") or {}).get("template") or {}).get("spec", {}).get("containers") or []
        env: dict[str, str] = {}
        for c in containers:
            for e in c.get("env") or []:
                if "value" in e:
                    env[e["name"]] = str(e["value"])
        db_url = env.get("SPRING_DATASOURCE_URL") or env.get("DB_URL") or ""
        if db_url:
            pg_host, pg_db = parse_jdbc_url(db_url)
            if pg_host not in APPROVED_K8S_PG_HOSTS:
                errors.append(f"k8s/{name}: DB host '{pg_host}' not in approved k3d local Postgres hosts")
            if not pg_db:
                errors.append(f"k8s/{name}: missing database name in DB URL")
        jwks_uri = env.get("SUPABASE_JWKS_URI", "")
        if jwks_uri:
            jwks_host, _ = _parse_generic_url(jwks_uri)
            if jwks_host not in APPROVED_LOCAL_JWKS_HOSTS:
                errors.append(f"k8s/{name}: SUPABASE_JWKS_URI host '{jwks_host}' not in approved local JWKS hosts")
        if name == "notification-service" and (env.get("FCM_CREDENTIALS_JSON", "").strip() or env.get("FCM_CREDENTIALS_PATH", "").strip()):
            errors.append("k8s/notification-service: FCM credentials must be empty")
        if name == "commerce-service" and allow_writes:
            if env.get("VNPAY_REFUND_ENABLED", "").lower() == "true":
                errors.append("k8s/commerce-service: VNPAY_REFUND_ENABLED must be false")
        if name == "gateway-service" and require_quota_disabled and env.get("HOMECARE_QUOTA_ENABLED", "").lower() == "true":
            errors.append("k8s/gateway-service: HOMECARE_QUOTA_ENABLED=true conflicts with capacity benchmark")

    for required in ("gateway-service", "booking-service", "commerce-service"):
        if required not in seen:
            errors.append(f"k8s: missing required deployment '{required}' in namespace 'homecare'")
    return errors


def _psql_scalar(pg_container: str, pg_user: str, db: str, sql: str) -> str:
    proc = _run(["docker", "exec", pg_container, "psql", "-U", pg_user, "-d", db, "-t", "-A", "-c", sql], check=True)
    return proc.stdout.strip()


def _verify_test_pg_identity(pg_container: str, pg_user: str) -> None:
    if pg_container != "postgres-test":
        raise RuntimeError(f"Refusing DB operation on non-test container '{pg_container}' (must be 'postgres-test')")
    meta = _inspect_container_meta(pg_container)
    project = (meta.get("labels") or {}).get("com.docker.compose.project", "")
    if project != APPROVED_COMPOSE_INFRA_PROJECT:
        raise RuntimeError(
            f"Refusing destructive DB operation: '{pg_container}' compose project is '{project}', expected '{APPROVED_COMPOSE_INFRA_PROJECT}'"
        )
    dbs = _psql_scalar(pg_container, pg_user, "postgres", "SELECT datname FROM pg_database WHERE datname LIKE '%_test' ORDER BY 1;")
    db_list = [d.strip() for d in dbs.splitlines() if d.strip()]
    if "booking_test" not in db_list or "commerce_test" not in db_list or "provider_test" not in db_list:
        raise RuntimeError(f"Refusing DB operation: '{pg_container}' missing *_test databases (found: {db_list})")


def cmd_preflight(args: argparse.Namespace) -> int:
    if args.target not in ("compose", "compose-test", "k8s"):
        print(f"FAIL: unsupported target '{args.target}'", file=sys.stderr)
        return 1
    if args.allow_writes and args.target == "compose":
        print("FAIL: write benchmarks are forbidden against DEV compose (:8080); use --target compose-test or k8s", file=sys.stderr)
        return 1

    if args.target == "compose-test":
        meta_map: dict[str, dict[str, Any]] = {}
        for c in COMPOSE_TEST_REQUIRED_CONTAINERS:
            try:
                meta_map[c] = _inspect_container_meta(c)
            except RuntimeError as exc:
                print(f"FAIL: {exc}", file=sys.stderr)
                return 1
        errors = validate_compose_test_runtime(
            meta_map,
            allow_writes=args.allow_writes,
            require_quota_disabled=args.require_quota_disabled,
        )
        if errors:
            for e in errors:
                print(f"FAIL: {e}", file=sys.stderr)
            return 1
        status, _ = _http_json(f"{DEFAULT_TEST_CFG['gateway_url']}/api/v1/service-categories")
        if status != 200:
            print(f"FAIL: isolated gateway {DEFAULT_TEST_CFG['gateway_url']} returned HTTP {status}", file=sys.stderr)
            return 1
        if args.allow_writes:
            j_status, _ = _http_json(f"{DEFAULT_TEST_CFG['jwks_url']}/health")
            if j_status != 200:
                print(f"FAIL: local JWKS {DEFAULT_TEST_CFG['jwks_url']}/health returned HTTP {j_status}", file=sys.stderr)
                return 1
    elif args.target == "k8s" and args.allow_writes:
        proc = _run(["kubectl", "--context", "k3d-homecare", "-n", "homecare", "get", "deploy", "-o", "json"], check=False)
        if proc.returncode != 0:
            print(f"FAIL: cannot verify isolated k3d-homecare cluster: {proc.stderr.strip()}", file=sys.stderr)
            return 1
        payload = json.loads(proc.stdout or "{}")
        errors = validate_k8s_deployments(
            payload,
            allow_writes=True,
            require_quota_disabled=args.require_quota_disabled,
        )
        if errors:
            for e in errors:
                print(f"FAIL: {e}", file=sys.stderr)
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

    _psql_scalar(
        pg,
        pg_user,
        "commerce_test",
        f"UPDATE inventories SET available_qty = {int(args.stock)}, reserved_qty = 0;",
    )
    _psql_scalar(
        pg,
        pg_user,
        "provider_test",
        "CREATE TABLE IF NOT EXISTS _bench_schedule_windows_baseline AS TABLE schedule_windows;",
    )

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


def run_integrity_checks(
    pg_container: str,
    pg_user: str,
    *,
    run_id: str | None = None,
    expected_bookings: int | None = None,
    expected_orders: int | None = None,
    require_expected: bool = True,
) -> dict[str, Any]:
    _verify_test_pg_identity(pg_container, pg_user)
    violations = {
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

    if run_id:
        safe_rid = run_id.replace("'", "")
        booking_where = f"notes = 'k6-measure-{safe_rid}'"
        order_where = f"idempotency_key LIKE 'k6-measure-{safe_rid}-%' AND payment_method = 'COD'"
    else:
        booking_where = "(notes LIKE 'k6-measure-%' OR notes LIKE 'k6-bench-%')"
        order_where = "(idempotency_key LIKE 'k6-measure-%' OR idempotency_key LIKE 'k6-o-%') AND payment_method = 'COD'"

    persisted_bookings = int(
        _psql_scalar(pg_container, pg_user, "booking_test", f"SELECT count(*) FROM bookings WHERE {booking_where};")
    )
    persisted_orders = int(
        _psql_scalar(pg_container, pg_user, "commerce_test", f"SELECT count(*) FROM orders WHERE {order_where};")
    )

    reconciliation_errors: list[str] = []
    if require_expected:
        if expected_bookings is None:
            reconciliation_errors.append("Missing expected hc_booking_created metric")
        if expected_orders is None:
            reconciliation_errors.append("Missing expected hc_order_created metric")
    if expected_bookings is not None and persisted_bookings != expected_bookings:
        reconciliation_errors.append(f"Booking count mismatch: expected={expected_bookings}, persisted={persisted_bookings}")
    if expected_orders is not None and persisted_orders != expected_orders:
        reconciliation_errors.append(f"Order count mismatch: expected={expected_orders}, persisted={persisted_orders}")

    passed = all(v == 0 for v in violations.values()) and not reconciliation_errors
    return {
        "passed": passed,
        "run_id": run_id,
        "violations": violations,
        "expected": {
            "bookings": expected_bookings,
            "orders": expected_orders,
        },
        "persisted": {
            "bookings": persisted_bookings,
            "orders": persisted_orders,
        },
        "reconciliation_errors": reconciliation_errors,
    }


def cmd_verify(args: argparse.Namespace) -> int:
    result = run_integrity_checks(
        DEFAULT_TEST_CFG["pg_container"],
        DEFAULT_TEST_CFG["pg_user"],
        run_id=args.run_id,
        expected_bookings=args.expected_bookings,
        expected_orders=args.expected_orders,
        require_expected=(args.expected_bookings is not None or args.expected_orders is not None),
    )
    print(json.dumps(result, indent=2))
    return 0 if result["passed"] else 1


def _cleanup_db(pg_container: str, pg_user: str, stock: int = 100000) -> None:
    _verify_test_pg_identity(pg_container, pg_user)
    bench_filter = "notes LIKE 'k6-measure-%' OR notes LIKE 'k6-warmup-%' OR notes LIKE 'k6-bench-%'"
    order_filter = "idempotency_key LIKE 'k6-%'"

    bench_booking_ids = [
        line.strip()
        for line in _psql_scalar(
            pg_container,
            pg_user,
            "booking_test",
            f"SELECT id::text FROM bookings WHERE {bench_filter};",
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
        f"""
        DELETE FROM booking_payments WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM warranty_commitment_snapshots WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM warranty_activation_snapshots WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM warranty_claims WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter})
            OR rework_booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM booking_parts_usage WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM booking_parts_requests WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM disputes WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM booking_history WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM booking_assignment_attempts WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM booking_allocation_saga WHERE booking_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM booking_outbox_events WHERE aggregate_id IN (SELECT id FROM bookings WHERE {bench_filter});
        DELETE FROM bookings WHERE {bench_filter};
        """,
    )
    _psql_scalar(
        pg_container,
        pg_user,
        "commerce_test",
        f"""
        DELETE FROM order_component_snapshots WHERE order_id IN (SELECT id FROM orders WHERE {order_filter});
        DELETE FROM inventory_reservation WHERE order_id IN (SELECT id FROM orders WHERE {order_filter});
        DELETE FROM payment_attempts WHERE order_id IN (SELECT id FROM orders WHERE {order_filter});
        DELETE FROM order_lines WHERE order_id IN (SELECT id FROM orders WHERE {order_filter});
        DELETE FROM commerce_outbox_events WHERE aggregate_id IN (SELECT id FROM orders WHERE {order_filter});
        DELETE FROM orders WHERE {order_filter};
        UPDATE inventories SET available_qty = {int(stock)}, reserved_qty = 0;
        """,
    )


def perform_reset(stock: int = 100000) -> dict[str, Any]:
    """Strict, verified reset of postgres-test, redis-test DB /1, and rabbitmq-test vhost test."""
    pg = DEFAULT_TEST_CFG["pg_container"]
    pg_user = DEFAULT_TEST_CFG["pg_user"]
    errors: list[str] = []
    checks: dict[str, Any] = {}

    try:
        _cleanup_db(pg, pg_user, stock=stock)
        rem_bookings = int(
            _psql_scalar(pg, pg_user, "booking_test", "SELECT count(*) FROM bookings WHERE notes LIKE 'k6-measure-%' OR notes LIKE 'k6-warmup-%' OR notes LIKE 'k6-bench-%';")
        )
        rem_orders = int(_psql_scalar(pg, pg_user, "commerce_test", "SELECT count(*) FROM orders WHERE idempotency_key LIKE 'k6-%';"))
        bad_inv = int(_psql_scalar(pg, pg_user, "commerce_test", f"SELECT count(*) FROM inventories WHERE available_qty <> {int(stock)} OR reserved_qty <> 0;"))
        checks["postgres"] = {"remaining_bookings": rem_bookings, "remaining_orders": rem_orders, "inventory_mismatch": bad_inv}
        if rem_bookings != 0 or rem_orders != 0 or bad_inv != 0:
            errors.append(f"PostgreSQL post-reset check failed: {checks['postgres']}")
    except Exception as exc:
        errors.append(f"PostgreSQL reset failed: {exc}")

    # Strict Redis FLUSHDB + DBSIZE verification
    flush = _run(["docker", "exec", DEFAULT_TEST_CFG["redis_container"], "redis-cli", "-n", DEFAULT_TEST_CFG["redis_db"], "FLUSHDB"], check=False)
    if flush.returncode != 0:
        errors.append(f"Redis FLUSHDB failed (rc={flush.returncode}): {flush.stderr.strip()}")
    else:
        dbsize = _run(["docker", "exec", DEFAULT_TEST_CFG["redis_container"], "redis-cli", "-n", DEFAULT_TEST_CFG["redis_db"], "DBSIZE"], check=False)
        if dbsize.returncode != 0:
            errors.append(f"Redis DBSIZE check failed (rc={dbsize.returncode}): {dbsize.stderr.strip()}")
        else:
            sz_str = dbsize.stdout.strip().split()[-1] if dbsize.stdout.strip() else "-1"
            sz = int(sz_str) if sz_str.isdigit() else -1
            checks["redis_dbsize"] = sz
            if sz != 0:
                errors.append(f"Redis DB /{DEFAULT_TEST_CFG['redis_db']} not empty after FLUSHDB (dbsize={sz})")

    # Strict RabbitMQ purge + ready-message verification
    vhost = DEFAULT_TEST_CFG["rabbitmq_vhost"]
    q_proc = _run(["docker", "exec", DEFAULT_TEST_CFG["rabbitmq_container"], "rabbitmqctl", "list_queues", "-p", vhost, "-q", "--no-table-headers", "name"], check=False)
    if q_proc.returncode != 0:
        errors.append(f"RabbitMQ list_queues failed (rc={q_proc.returncode}): {q_proc.stderr.strip()}")
    else:
        queues = [line.strip() for line in q_proc.stdout.splitlines() if line.strip()]
        for q in queues:
            p_res = _run(["docker", "exec", DEFAULT_TEST_CFG["rabbitmq_container"], "rabbitmqctl", "purge_queue", "-p", vhost, q], check=False)
            if p_res.returncode != 0:
                errors.append(f"RabbitMQ purge_queue '{q}' failed (rc={p_res.returncode}): {p_res.stderr.strip()}")
        rem_proc = _run(["docker", "exec", DEFAULT_TEST_CFG["rabbitmq_container"], "rabbitmqctl", "list_queues", "-p", vhost, "-q", "--no-table-headers", "name", "messages_ready"], check=False)
        if rem_proc.returncode != 0:
            errors.append(f"RabbitMQ post-purge check failed (rc={rem_proc.returncode}): {rem_proc.stderr.strip()}")
        else:
            pending: dict[str, int] = {}
            for line in rem_proc.stdout.splitlines():
                parts = line.strip().split()
                if len(parts) == 2 and parts[1].isdigit() and int(parts[1]) > 0:
                    pending[parts[0]] = int(parts[1])
            checks["rabbitmq_pending"] = pending
            if pending:
                errors.append(f"RabbitMQ vhost '{vhost}' still has pending messages after purge: {pending}")

    return {"passed": len(errors) == 0, "checks": checks, "errors": errors}


def cmd_cleanup(args: argparse.Namespace) -> int:
    _cleanup_db(DEFAULT_TEST_CFG["pg_container"], DEFAULT_TEST_CFG["pg_user"], stock=int(args.stock))
    print("PASS: cleaned synthetic k6-* bookings, orders, reservations, outbox rows, and restored inventory in postgres-test")
    return 0


def cmd_reset(args: argparse.Namespace) -> int:
    result = perform_reset(stock=int(args.stock))
    if not result["passed"]:
        print(f"FAIL: reset verification failed: {result['errors']}", file=sys.stderr)
        return 1
    print(f"PASS: verified reset of postgres-test, redis-test DB /{DEFAULT_TEST_CFG['redis_db']}, and rabbitmq-test vhost '{DEFAULT_TEST_CFG['rabbitmq_vhost']}'")
    return 0


def classify_k6_run(scenario: str, exit_code: int, metrics: dict[str, Any] | None) -> dict[str, Any]:
    """Distinguish execution errors, threshold violations, and intentional breakpoint crossings."""
    is_breakpoint = scenario in BREAKPOINT_SCENARIOS
    if metrics is None:
        return {
            "status": "EXECUTION_ERROR",
            "slo_passed": False,
            "http_success": False,
            "exit_ok": False,
        }
    http_success = metrics["failure_ratio"] == 0.0 and (metrics.get("infra_error_ratio") in (None, 0.0))
    if exit_code == 0:
        return {
            "status": "PASSED",
            "slo_passed": True,
            "http_success": http_success,
            "exit_ok": True,
        }
    if exit_code == 99:
        if is_breakpoint:
            return {
                "status": "BREAKPOINT_REACHED",
                "slo_passed": False,
                "http_success": http_success,
                "exit_ok": True,
            }
        return {
            "status": "THRESHOLD_FAILED",
            "slo_passed": False,
            "http_success": http_success,
            "exit_ok": False,
        }
    return {
        "status": "EXECUTION_ERROR",
        "slo_passed": False,
        "http_success": http_success,
        "exit_ok": False,
    }


def build_k6_command(
    *,
    runner: str,
    k6_image: str,
    out_dir: Path,
    run_index: int,
    env_vars: dict[str, str],
) -> tuple[list[str], dict[str, str] | None]:
    """Build identical workload command + env for --runner docker and --runner native."""
    summary_name = f"run-{run_index}.json"
    if runner == "docker":
        env_flags: list[str] = []
        for k, v in sorted(env_vars.items()):
            env_flags.extend(["-e", f"{k}={v}"])
        cmd = [
            "docker", "run", "--rm", "--network=host",
            "-v", f"{PERF_DIR}:/perf:ro",
            "-v", f"{out_dir}:/out",
            *env_flags,
            k6_image, "run", "--no-color", "--quiet",
            "--summary-export", f"/out/{summary_name}",
            "/perf/run.js",
        ]
        return cmd, None
    if runner == "native":
        cmd = [
            "k6", "run", "--no-color", "--quiet",
            "--summary-export", str(out_dir / summary_name),
            str(PERF_DIR / "run.js"),
        ]
        return cmd, {**os.environ, **env_vars}
    raise ValueError(f"Unsupported runner: {runner}")


def _detect_k6_version(runner: str, k6_image: str) -> str:
    cmd = ["docker", "run", "--rm", k6_image, "version"] if runner == "docker" else ["k6", "version"]
    proc = _run(cmd, check=False)
    if proc.returncode == 0 and proc.stdout.strip():
        return proc.stdout.strip().splitlines()[0]
    return "unknown"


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


def _median_optional(values: list[float | int | None]) -> float | None:
    present = [float(v) for v in values if v is not None]
    if len(present) != len(values) or not present:
        return None
    return round(float(statistics.median(present)), 4)


def build_report_bundle(
    out_dir: Path,
    *,
    scenario: str,
    target: str,
    run_records: list[dict[str, Any]],
    k6_version: str = "unknown",
    prom_snapshot: dict[str, Any] | None = None,
    env_summary: dict[str, Any] | None = None,
) -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    metric_keys = [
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
    valid_metrics = [r["metrics"] for r in run_records if r.get("metrics")]
    median = {k: _median_optional([m.get(k) for m in valid_metrics]) for k in metric_keys} if valid_metrics else {}

    all_integrity_ok = all(r["integrity"]["passed"] for r in run_records if r.get("integrity") is not None)
    has_integrity = any(r.get("integrity") is not None for r in run_records)
    all_slo_ok = bool(run_records) and all(r.get("slo_passed") for r in run_records)
    all_http_ok = bool(run_records) and all(r.get("http_success") for r in run_records)
    all_exit_ok = bool(run_records) and all(r.get("exit_ok") for r in run_records)
    overall_passed = all_exit_ok and (all_integrity_ok if has_integrity else True)

    machine = _collect_machine_specs()
    bundle = {
        "scenario": scenario,
        "target": target,
        "k6Version": k6_version,
        "runCount": len(run_records),
        "overallPassed": overall_passed,
        "allSloPassed": all_slo_ok,
        "allHttpSuccess": all_http_ok,
        "allIntegrityPassed": all_integrity_ok if has_integrity else None,
        "machine": machine,
        "environment": env_summary or {},
        "median": median,
        "runs": run_records,
        "prometheus": prom_snapshot or {},
    }

    (out_dir / "summary.json").write_text(json.dumps(bundle, indent=2), encoding="utf-8")

    csv_cols = ["run", "run_id", "exit_code", "status", "slo_passed", "http_success", "integrity_passed", *metric_keys]
    with (out_dir / "summary.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(csv_cols)
        for r in run_records:
            m = r.get("metrics") or {}
            integ = r.get("integrity")
            writer.writerow([
                f"run-{r['run']}",
                r.get("run_id", ""),
                r.get("exit_code", ""),
                r.get("status", ""),
                r.get("slo_passed", ""),
                r.get("http_success", ""),
                integ["passed"] if isinstance(integ, dict) else "",
                *[m.get(k, "") for k in metric_keys],
            ])
        writer.writerow(["median", "", "", "PASS" if overall_passed else "FAIL", all_slo_ok, all_http_ok, all_integrity_ok if has_integrity else "", *[median.get(k, "") for k in metric_keys]])

    def _fmt(v: Any, suffix: str = "") -> str:
        if v is None:
            return "N/A"
        if isinstance(v, float):
            return f"{v:.2f}{suffix}"
        return f"{v}{suffix}"

    md_lines = [
        f"# HomeCare Benchmark Report — `{scenario}` ({target})",
        "",
        f"- **Git SHA:** `{machine['gitSha']}`",
        f"- **k6 Version:** `{k6_version}`",
        f"- **Machine:** `{machine['cpuCount']} vCPU`, `{machine['memoryGiB']} GiB RAM`",
        f"- **Runs:** `{len(run_records)}`",
        f"- **Overall Verdict:** `{'PASS' if overall_passed else 'FAIL'}` (HTTP Success: `{all_http_ok}`, SLO Compliance: `{all_slo_ok}`, Integrity: `{all_integrity_ok if has_integrity else 'N/A'}`)",
        "",
        "## Per-Run Breakdown (`{phase:measure}`)",
        "",
        "| Run | Exit | Status | HTTP OK | SLO OK | Integrity | Reqs | Read / Booking / Order | P50 / P95 / P99 (ms) | Dropped |",
        "| --- | ---: | --- | :---: | :---: | :---: | ---: | --- | --- | ---: |",
    ]
    for r in run_records:
        m = r.get("metrics") or {}
        integ = r.get("integrity")
        integ_str = "PASS" if (integ and integ.get("passed")) else ("FAIL" if integ else "N/A")
        md_lines.append(
            f"| run-{r['run']} | {r.get('exit_code')} | `{r.get('status')}` | {r.get('http_success')} | {r.get('slo_passed')} | {integ_str} | "
            f"{_fmt(m.get('reqs'))} | {_fmt(m.get('read_reqs'))} / {_fmt(m.get('bookings_created'))} / {_fmt(m.get('orders_created'))} | "
            f"{_fmt(m.get('p50_ms'))} / {_fmt(m.get('p95_ms'))} / {_fmt(m.get('p99_ms'))} | {_fmt(m.get('dropped_iterations'))} |"
        )
    if median:
        md_lines.extend([
            "",
            "## Median (`{phase:measure}`)",
            "",
            f"- **Achieved RPS:** `{_fmt(median.get('rps'))}`",
            f"- **P50 / P95 / P99 / Max (ms):** `{_fmt(median.get('p50_ms'))} / {_fmt(median.get('p95_ms'))} / {_fmt(median.get('p99_ms'))} / {_fmt(median.get('max_ms'))}`",
            f"- **Dropped Iterations:** `{_fmt(median.get('dropped_iterations'))}`",
        ])
    (out_dir / "report.md").write_text("\n".join(md_lines) + "\n", encoding="utf-8")

    html_doc = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>HomeCare Benchmark — {html_lib.escape(scenario)}</title>
<style>body{{font-family:system-ui,sans-serif;max-width:1080px;margin:2rem auto;padding:0 1rem}}table{{border-collapse:collapse;width:100%}}th,td{{border:1px solid #ddd;padding:8px;text-align:right}}th:first-child,td:first-child{{text-align:left}}</style>
</head><body><h1>HomeCare Benchmark — {html_lib.escape(scenario)} ({html_lib.escape(target)})</h1>
<p>Git SHA: <code>{html_lib.escape(str(machine['gitSha']))}</code> | k6: <code>{html_lib.escape(k6_version)}</code> | Verdict: <strong>{'PASS' if overall_passed else 'FAIL'}</strong></p>
<table><thead><tr><th>Run</th><th>Exit</th><th>Status</th><th>HTTP OK</th><th>SLO OK</th><th>Integrity</th><th>Reqs</th><th>P50 ms</th><th>P95 ms</th><th>P99 ms</th><th>Bookings</th><th>Orders</th><th>Dropped</th></tr></thead><tbody>
"""
    for r in run_records:
        m = r.get("metrics") or {}
        integ = r.get("integrity")
        integ_str = "PASS" if (integ and integ.get("passed")) else ("FAIL" if integ else "N/A")
        html_doc += (
            f"<tr><td>run-{r['run']}</td><td>{r.get('exit_code')}</td><td>{html_lib.escape(str(r.get('status')))}</td>"
            f"<td>{r.get('http_success')}</td><td>{r.get('slo_passed')}</td><td>{integ_str}</td>"
            f"<td>{_fmt(m.get('reqs'))}</td><td>{_fmt(m.get('p50_ms'))}</td><td>{_fmt(m.get('p95_ms'))}</td><td>{_fmt(m.get('p99_ms'))}</td>"
            f"<td>{_fmt(m.get('bookings_created'))}</td><td>{_fmt(m.get('orders_created'))}</td><td>{_fmt(m.get('dropped_iterations'))}</td></tr>\n"
        )
    html_doc += "</tbody></table></body></html>\n"
    (out_dir / "report.html").write_text(html_doc, encoding="utf-8")
    return bundle


def cmd_report(args: argparse.Namespace) -> int:
    run_records = []
    for idx, p in enumerate(args.files, 1):
        m = extract_run(Path(p))
        verdict = classify_k6_run(args.scenario, 0 if m.get("thresholds_ok", True) else 99, m)
        run_records.append({
            "run": idx,
            "run_id": Path(p).stem,
            "exit_code": 0 if verdict["slo_passed"] else 99,
            **verdict,
            "metrics": m,
            "thresholds": m.get("thresholds", {}),
            "integrity": None,
            "reset": None,
        })
    out_dir = Path(args.out_dir)
    bundle = build_report_bundle(out_dir, scenario=args.scenario, target=args.target, run_records=run_records)
    print(f"REPORT WRITTEN: {out_dir} (overallPassed={bundle['overallPassed']})")
    return 0 if bundle["overallPassed"] else 1


def cmd_run(args: argparse.Namespace) -> int:
    is_write = args.scenario in WRITE_SCENARIOS
    pf_args = argparse.Namespace(target=args.target, allow_writes=is_write, require_quota_disabled=not args.allow_quota)
    if cmd_preflight(pf_args) != 0:
        return 1

    batch_id = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6]
    out_dir = PERF_DIR / "reports" / f"{args.target}-{args.scenario}-{batch_id}"
    out_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(out_dir, 0o777)
    except OSError:
        pass

    k6_version = _detect_k6_version(args.runner, args.k6_image)
    git_sha = _run(["git", "rev-parse", "--short", "HEAD"], check=False).stdout.strip() or "unknown"
    run_records: list[dict[str, Any]] = []
    abort_reason: str | None = None

    for idx in range(1, int(args.runs) + 1):
        run_id = f"{batch_id}-r{idx}"
        reset_result: dict[str, Any] | None = None
        if is_write and args.reset_between_runs and args.target == "compose-test":
            reset_result = perform_reset(stock=100000)
            if not reset_result["passed"]:
                abort_reason = f"Reset failed before run-{idx}: {reset_result['errors']}"
                print(f"FAIL: {abort_reason}", file=sys.stderr)
                break

        env_vars = {
            "HC_CASE": args.scenario,
            "HC_TARGET": args.target,
            "HC_RUN": run_id,
            "HC_WRITES": "local-only" if is_write else "disabled",
        }
        if args.rate is not None:
            env_vars["HC_RATE"] = str(args.rate)
        if args.duration:
            env_vars["HC_DURATION"] = args.duration
        if args.warmup:
            env_vars["HC_WARMUP"] = args.warmup

        cmd, proc_env = build_k6_command(
            runner=args.runner,
            k6_image=args.k6_image,
            out_dir=out_dir,
            run_index=idx,
            env_vars=env_vars,
        )
        print(f"=== Running {args.scenario} ({idx}/{args.runs}) against {args.target} via {args.runner} ===")
        proc = _run(cmd, check=False, capture=False, env=proc_env)
        summary_file = out_dir / f"run-{idx}.json"
        metrics = extract_run(summary_file) if summary_file.exists() else None
        verdict = classify_k6_run(args.scenario, proc.returncode, metrics)

        integrity: dict[str, Any] | None = None
        if is_write and args.target == "compose-test":
            exp_bookings = metrics.get("bookings_created") if metrics else None
            exp_orders = metrics.get("orders_created") if metrics else None
            integrity = run_integrity_checks(
                DEFAULT_TEST_CFG["pg_container"],
                DEFAULT_TEST_CFG["pg_user"],
                run_id=run_id,
                expected_bookings=exp_bookings,
                expected_orders=exp_orders,
                require_expected=True,
            )

        record = {
            "run": idx,
            "run_id": run_id,
            "git_sha": git_sha,
            "k6_version": k6_version,
            "target_rps": args.rate,
            "achieved_rps": metrics.get("rps") if metrics else None,
            "exit_code": proc.returncode,
            **verdict,
            "thresholds": metrics.get("thresholds", {}) if metrics else {},
            "reset": reset_result,
            "integrity": integrity,
            "expected_writes": integrity["expected"] if integrity else None,
            "persisted_writes": integrity["persisted"] if integrity else None,
            "metrics": metrics,
        }
        run_records.append(record)

        if verdict["status"] == "EXECUTION_ERROR":
            abort_reason = f"k6 execution error on run-{idx} (exit_code={proc.returncode})"
            print(f"FAIL: {abort_reason}", file=sys.stderr)
            break
        if integrity is not None and not integrity["passed"]:
            abort_reason = f"Data integrity violation on run-{idx}: {integrity['reconciliation_errors'] or integrity['violations']}"
            print(f"FAIL: {abort_reason}", file=sys.stderr)
            break

    prom = _collect_prom_snapshot(DEFAULT_TEST_CFG["prometheus_url"]) if args.target == "compose-test" else {}
    bundle = build_report_bundle(
        out_dir,
        scenario=args.scenario,
        target=args.target,
        run_records=run_records,
        k6_version=k6_version,
        prom_snapshot=prom,
        env_summary={"runner": args.runner, "k6Image": args.k6_image if args.runner == "docker" else "native", "targetRps": args.rate, "duration": args.duration, "warmup": args.warmup},
    )

    if abort_reason:
        print(f"FAIL: benchmark aborted ({abort_reason}) -> report saved at {out_dir}/report.md", file=sys.stderr)
        return 1
    if not bundle["overallPassed"]:
        print(f"FAIL: required thresholds or integrity failed -> report saved at {out_dir}/report.md", file=sys.stderr)
        return 99 if any(r["status"] == "THRESHOLD_FAILED" for r in run_records) else 1

    print(f"PASS: benchmark complete -> {out_dir}/report.md (median P95={bundle['median'].get('p95_ms')}ms)")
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
    p_ver.add_argument("--run-id", default=None)
    p_ver.add_argument("--expected-bookings", type=int, default=None)
    p_ver.add_argument("--expected-orders", type=int, default=None)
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
    p_run.add_argument("--runner", choices=["docker", "native"], default="docker")
    p_run.add_argument("--k6-image", default=PINNED_K6_IMAGE)
    p_run.set_defaults(func=cmd_run)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
