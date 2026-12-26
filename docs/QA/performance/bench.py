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
import base64
import csv
import hashlib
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
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any

PERF_DIR = Path(__file__).resolve().parent
REPO_ROOT = PERF_DIR.parents[2]
sys.path.insert(0, str(PERF_DIR))
from summarize import extract_run  # noqa: E402

PINNED_K6_IMAGE = "grafana/k6:2.4.0"
BENCH_NAMESPACE = uuid.UUID("a1c2e3f4-5678-49ab-9cde-1234567890ab")
E2E_NAMESPACE = uuid.UUID("7f3b5c1a-4b2e-4f8d-9a2b-6d1e0c4f8a10")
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
APPROVED_K8S_CONTEXT = "k3d-homecare"
APPROVED_K8S_NAMESPACE = "homecare"

K8S_SERVICE_DB_DEPLOYMENTS = (
    "booking-service",
    "commerce-service",
    "provider-service",
    "household-service",
    "notification-service",
    "review-service",
    "media-service",
)
K8S_REQUIRED_DEPLOYMENTS = ("gateway-service", *K8S_SERVICE_DB_DEPLOYMENTS)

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


def _decode_secret_map(secret_obj: dict[str, Any]) -> dict[str, str]:
    """Decode Kubernetes Secret data/stringData in memory only; never log returned values."""
    resolved: dict[str, str] = {}
    for k, v in (secret_obj.get("stringData") or {}).items():
        resolved[str(k)] = str(v)
    for k, v in (secret_obj.get("data") or {}).items():
        if v is None:
            continue
        try:
            resolved[str(k)] = base64.b64decode(str(v)).decode("utf-8", errors="replace")
        except Exception:
            resolved[str(k)] = ""
    return resolved


def _resolve_k8s_container_env(
    dep_name: str,
    containers: list[dict[str, Any]],
    *,
    configmaps: dict[str, dict[str, str]],
    secrets: dict[str, dict[str, str]],
) -> tuple[dict[str, str], list[str]]:
    """Resolve effective env from envFrom (configMapRef/secretRef) and env (value/valueFrom)."""
    env: dict[str, str] = {}
    errors: list[str] = []
    for c in containers:
        for src in c.get("envFrom") or []:
            cm_ref = src.get("configMapRef")
            if isinstance(cm_ref, dict) and cm_ref.get("name"):
                cm_name = str(cm_ref["name"])
                if cm_name in configmaps:
                    env.update(configmaps[cm_name])
                elif not cm_ref.get("optional"):
                    errors.append(f"k8s/{dep_name}: referenced ConfigMap '{cm_name}' not found")
            sec_ref = src.get("secretRef")
            if isinstance(sec_ref, dict) and sec_ref.get("name"):
                sec_name = str(sec_ref["name"])
                if sec_name in secrets:
                    env.update(secrets[sec_name])
                elif not sec_ref.get("optional"):
                    errors.append(f"k8s/{dep_name}: referenced Secret '{sec_name}' not found")
        for e in c.get("env") or []:
            key_name = e.get("name")
            if not key_name:
                continue
            if "value" in e and e["value"] is not None:
                env[str(key_name)] = str(e["value"])
                continue
            vf = e.get("valueFrom") or {}
            cm_key = vf.get("configMapKeyRef")
            if isinstance(cm_key, dict) and cm_key.get("name") and cm_key.get("key"):
                cm_name, ref_key = str(cm_key["name"]), str(cm_key["key"])
                if cm_name in configmaps and ref_key in configmaps[cm_name]:
                    env[str(key_name)] = configmaps[cm_name][ref_key]
                elif not cm_key.get("optional"):
                    errors.append(f"k8s/{dep_name}: missing ConfigMap key '{cm_name}.{ref_key}' for env '{key_name}'")
                continue
            sec_key = vf.get("secretKeyRef")
            if isinstance(sec_key, dict) and sec_key.get("name") and sec_key.get("key"):
                sec_name, ref_key = str(sec_key["name"]), str(sec_key["key"])
                if sec_name in secrets and ref_key in secrets[sec_name]:
                    env[str(key_name)] = secrets[sec_name][ref_key]
                elif not sec_key.get("optional"):
                    errors.append(f"k8s/{dep_name}: missing Secret key '{sec_name}.{ref_key}' for env '{key_name}'")
    return env, errors


def validate_k8s_deployments(
    deployments_payload: dict[str, Any],
    *,
    configmaps_payload: dict[str, Any] | None = None,
    secrets_payload: dict[str, Any] | None = None,
    allow_writes: bool,
    require_quota_disabled: bool = False,
    kube_context: str = APPROVED_K8S_CONTEXT,
) -> list[str]:
    """Fail-closed allowlist validation for isolated Kubernetes (k3d-homecare) write benchmarks."""
    errors: list[str] = []
    if kube_context != APPROVED_K8S_CONTEXT:
        errors.append(f"k8s: kube context '{kube_context}' is not approved '{APPROVED_K8S_CONTEXT}'")

    items = deployments_payload.get("items") or []
    if not items:
        return [*errors, f"No deployments found in isolated {APPROVED_K8S_CONTEXT} namespace '{APPROVED_K8S_NAMESPACE}'"]

    configmaps: dict[str, dict[str, str]] = {}
    for cm in (configmaps_payload or {}).get("items") or []:
        cm_name = (cm.get("metadata") or {}).get("name")
        if cm_name:
            configmaps[str(cm_name)] = {str(k): str(v) for k, v in (cm.get("data") or {}).items()}

    secrets: dict[str, dict[str, str]] = {}
    for sec in (secrets_payload or {}).get("items") or []:
        sec_name = (sec.get("metadata") or {}).get("name")
        if sec_name:
            secrets[str(sec_name)] = _decode_secret_map(sec)

    by_name: dict[str, dict[str, Any]] = {}
    for dep in items:
        meta = dep.get("metadata") or {}
        name = str(meta.get("name") or "unknown")
        by_name[name] = dep

    for required in K8S_REQUIRED_DEPLOYMENTS:
        if required not in by_name:
            errors.append(f"k8s: missing required deployment '{required}' in namespace '{APPROVED_K8S_NAMESPACE}'")

    for name in K8S_REQUIRED_DEPLOYMENTS:
        dep = by_name.get(name)
        if dep is None:
            continue
        meta = dep.get("metadata") or {}
        ns = str(meta.get("namespace") or "")
        if ns != APPROVED_K8S_NAMESPACE:
            errors.append(f"k8s/{name}: namespace '{ns}' must be '{APPROVED_K8S_NAMESPACE}'")

        containers = ((dep.get("spec") or {}).get("template") or {}).get("spec", {}).get("containers") or []
        if not containers:
            errors.append(f"k8s/{name}: deployment has no containers defined")
            continue

        env, ref_errors = _resolve_k8s_container_env(name, containers, configmaps=configmaps, secrets=secrets)
        errors.extend(ref_errors)

        # Auth / JWKS check (required on gateway, validated wherever declared)
        jwks_uri = env.get("SUPABASE_JWKS_URI", "").strip()
        if name == "gateway-service" or jwks_uri:
            if not jwks_uri:
                errors.append(f"k8s/{name}: missing required SUPABASE_JWKS_URI")
            else:
                jwks_host, _ = _parse_generic_url(jwks_uri)
                if jwks_host not in APPROVED_LOCAL_JWKS_HOSTS:
                    errors.append(f"k8s/{name}: SUPABASE_JWKS_URI host '{jwks_host}' not in approved local JWKS hosts")

        # Redis check (required on every workload)
        redis_url = env.get("REDIS_URL", "").strip()
        if not redis_url:
            errors.append(f"k8s/{name}: missing required REDIS_URL")
        else:
            r_host, _ = _parse_generic_url(redis_url)
            if r_host not in APPROVED_K8S_REDIS_HOSTS:
                errors.append(f"k8s/{name}: REDIS_URL host '{r_host}' not in approved k3d local Redis hosts")

        # Database + RabbitMQ checks (required on all 7 business services)
        if name in K8S_SERVICE_DB_DEPLOYMENTS:
            db_url = (env.get("SPRING_DATASOURCE_URL") or env.get("DB_URL") or "").strip()
            if not db_url:
                errors.append(f"k8s/{name}: missing required SPRING_DATASOURCE_URL/DB_URL")
            else:
                pg_host, pg_db = parse_jdbc_url(db_url)
                if pg_host not in APPROVED_K8S_PG_HOSTS:
                    errors.append(f"k8s/{name}: DB host '{pg_host}' not in approved k3d local Postgres hosts")
                if not pg_db:
                    errors.append(f"k8s/{name}: missing database name in DB URL")

            rmq_url = env.get("RABBITMQ_URL", "").strip()
            if not rmq_url:
                errors.append(f"k8s/{name}: missing required RABBITMQ_URL")
            else:
                mq_host, _ = _parse_generic_url(rmq_url)
                if mq_host not in APPROVED_K8S_RMQ_HOSTS:
                    errors.append(f"k8s/{name}: RABBITMQ_URL host '{mq_host}' not in approved k3d local RabbitMQ hosts")

        # External side-effect guards
        if name == "notification-service":
            if env.get("FCM_CREDENTIALS_JSON", "").strip() or env.get("FCM_CREDENTIALS_PATH", "").strip():
                errors.append("k8s/notification-service: FCM credentials must be empty")
        if name == "commerce-service" and allow_writes:
            if env.get("VNPAY_REFUND_ENABLED", "").strip().lower() != "false":
                errors.append("k8s/commerce-service: VNPAY_REFUND_ENABLED must be 'false' for write benchmarks")
            if env.get("COMMERCE_COD_ENABLED", "").strip().lower() != "true":
                errors.append("k8s/commerce-service: COMMERCE_COD_ENABLED must be 'true' for COD-only write benchmarks")
        if name == "gateway-service" and require_quota_disabled:
            if env.get("HOMECARE_QUOTA_ENABLED", "").strip().lower() == "true":
                errors.append("k8s/gateway-service: HOMECARE_QUOTA_ENABLED=true conflicts with capacity benchmark")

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


def _verify_test_redis_identity(redis_container: str, redis_db: str) -> None:
    if redis_container != "redis-test":
        raise RuntimeError(f"Refusing Redis reset on non-test container '{redis_container}' (must be 'redis-test')")
    meta = _inspect_container_meta(redis_container)
    project = (meta.get("labels") or {}).get("com.docker.compose.project", "")
    if project != APPROVED_COMPOSE_INFRA_PROJECT:
        raise RuntimeError(
            f"Refusing destructive Redis operation: '{redis_container}' compose project is '{project}', expected '{APPROVED_COMPOSE_INFRA_PROJECT}'"
        )
    if str(redis_db) != DEFAULT_TEST_CFG["redis_db"]:
        raise RuntimeError(f"Refusing Redis reset on DB /{redis_db} (must be /{DEFAULT_TEST_CFG['redis_db']})")
    ping = _run(["docker", "exec", redis_container, "redis-cli", "-n", str(redis_db), "PING"], check=False)
    if ping.returncode != 0 or "PONG" not in (ping.stdout or "").upper():
        raise RuntimeError(f"Redis '{redis_container}' DB /{redis_db} PING failed (rc={ping.returncode}): {ping.stderr.strip()}")


def _verify_test_rabbitmq_identity(rmq_container: str, vhost: str) -> None:
    if rmq_container != "rabbitmq-test":
        raise RuntimeError(f"Refusing RabbitMQ reset on non-test container '{rmq_container}' (must be 'rabbitmq-test')")
    meta = _inspect_container_meta(rmq_container)
    project = (meta.get("labels") or {}).get("com.docker.compose.project", "")
    if project != APPROVED_COMPOSE_INFRA_PROJECT:
        raise RuntimeError(
            f"Refusing destructive RabbitMQ operation: '{rmq_container}' compose project is '{project}', expected '{APPROVED_COMPOSE_INFRA_PROJECT}'"
        )
    if vhost != DEFAULT_TEST_CFG["rabbitmq_vhost"]:
        raise RuntimeError(f"Refusing RabbitMQ reset on vhost '{vhost}' (must be '{DEFAULT_TEST_CFG['rabbitmq_vhost']}')")
    vh = _run(["docker", "exec", rmq_container, "rabbitmqctl", "list_vhosts", "-q", "--no-table-headers"], check=False)
    if vh.returncode != 0:
        raise RuntimeError(f"RabbitMQ '{rmq_container}' list_vhosts failed (rc={vh.returncode}): {vh.stderr.strip()}")
    vhosts = [line.strip() for line in vh.stdout.splitlines() if line.strip()]
    if vhost not in vhosts:
        raise RuntimeError(f"RabbitMQ '{rmq_container}' missing approved vhost '{vhost}' (found: {vhosts})")


def validate_reset_infrastructure(
    *,
    pg_container: str | None = None,
    pg_user: str | None = None,
    redis_container: str | None = None,
    redis_db: str | None = None,
    rmq_container: str | None = None,
    rmq_vhost: str | None = None,
) -> list[str]:
    """Non-destructive identity preflight for Postgres, Redis, and RabbitMQ before any reset mutation."""
    errors: list[str] = []
    for label, fn in (
        ("postgres", lambda: _verify_test_pg_identity(pg_container or DEFAULT_TEST_CFG["pg_container"], pg_user or DEFAULT_TEST_CFG["pg_user"])),
        ("redis", lambda: _verify_test_redis_identity(redis_container or DEFAULT_TEST_CFG["redis_container"], redis_db or DEFAULT_TEST_CFG["redis_db"])),
        ("rabbitmq", lambda: _verify_test_rabbitmq_identity(rmq_container or DEFAULT_TEST_CFG["rabbitmq_container"], rmq_vhost or DEFAULT_TEST_CFG["rabbitmq_vhost"])),
    ):
        try:
            fn()
        except Exception as exc:
            errors.append(f"{label}: {exc}")
    return errors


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
        dep_proc = _run(["kubectl", "--context", APPROVED_K8S_CONTEXT, "-n", APPROVED_K8S_NAMESPACE, "get", "deploy", "-o", "json"], check=False)
        if dep_proc.returncode != 0:
            print(f"FAIL: cannot verify isolated {APPROVED_K8S_CONTEXT} cluster: {dep_proc.stderr.strip()}", file=sys.stderr)
            return 1
        cm_proc = _run(["kubectl", "--context", APPROVED_K8S_CONTEXT, "-n", APPROVED_K8S_NAMESPACE, "get", "configmap", "-o", "json"], check=False)
        if cm_proc.returncode != 0:
            print(f"FAIL: cannot read ConfigMaps from {APPROVED_K8S_CONTEXT}/{APPROVED_K8S_NAMESPACE}: {cm_proc.stderr.strip()}", file=sys.stderr)
            return 1
        sec_proc = _run(["kubectl", "--context", APPROVED_K8S_CONTEXT, "-n", APPROVED_K8S_NAMESPACE, "get", "secret", "-o", "json"], check=False)
        if sec_proc.returncode != 0:
            print(f"FAIL: cannot read Secrets from {APPROVED_K8S_CONTEXT}/{APPROVED_K8S_NAMESPACE}: {sec_proc.stderr.strip()}", file=sys.stderr)
            return 1
        errors = validate_k8s_deployments(
            json.loads(dep_proc.stdout or "{}"),
            configmaps_payload=json.loads(cm_proc.stdout or "{}"),
            secrets_payload=json.loads(sec_proc.stdout or "{}"),
            allow_writes=True,
            require_quota_disabled=args.require_quota_disabled,
            kube_context=APPROVED_K8S_CONTEXT,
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


def calculate_workload_demand(
    scenario: str,
    target: str,
    *,
    rate: int | None = None,
    duration: str | None = None,
    warmup: str | None = None,
    safety_margin: float = 1.25,
) -> dict[str, Any]:
    """Compute exact workload demand using scenarios.mjs as the single source of truth."""
    overrides: dict[str, Any] = {}
    if rate is not None:
        overrides["rate"] = int(rate)
    if duration:
        overrides["duration"] = duration
    if warmup:
        overrides["warmupDuration"] = warmup
    script = (
        "import { estimateScenarioDemand } from './scenarios.mjs';"
        f"const out = estimateScenarioDemand({json.dumps(scenario)}, {json.dumps(target)}, {json.dumps(overrides)}, {float(safety_margin)});"
        "console.log(JSON.stringify(out));"
    )
    proc = subprocess.run(["node", "--input-type=module", "-e", script], cwd=str(Path(__file__).resolve().parent), check=True, capture_output=True, text=True)
    return json.loads(proc.stdout.strip())


def validate_fixture_capacity(fixtures: dict[str, Any], demand: dict[str, Any]) -> list[str]:
    """Pre-run capacity gate: block execution if prepared fixtures cannot satisfy workload demand."""
    errors: list[str] = []
    cap = fixtures.get("bookingCapacity") or {}
    dataset = fixtures.get("dataset") or {}

    req_measure = int(demand.get("requiredMeasureBookings") or 0)
    req_warmup = int(demand.get("requiredWarmupBookings") or 0)
    req_orders = int(demand.get("requiredOrders") or 0)

    avail_measure = cap.get("usableMeasureSlots")
    avail_warmup = cap.get("usableWarmupSlots")
    eligible_techs = cap.get("eligibleTechnicians")

    if req_measure > 0:
        if avail_measure is None or eligible_techs is None:
            errors.append(
                f"BLOCKED: fixtures missing verified bookingCapacity metadata for {demand.get('scenario')} "
                f"(need {req_measure} measure booking slots). Re-run: python docs/QA/performance/bench.py prepare "
                f"--scenario {demand.get('scenario')}"
            )
        elif int(avail_measure) < req_measure:
            errors.append(
                f"FIXTURE_EXHAUSTED: usable measure booking slots ({avail_measure}) < required ({req_measure}, "
                f"expected={demand.get('expectedMeasureBookings')} x margin={demand.get('safetyMargin')}). "
                f"Re-run: python docs/QA/performance/bench.py prepare --scenario {demand.get('scenario')}"
            )
    if req_warmup > 0 and avail_warmup is not None and int(avail_warmup) < req_warmup:
        errors.append(
            f"FIXTURE_EXHAUSTED: usable warmup booking slots ({avail_warmup}) < required ({req_warmup}). "
            f"Re-run: python docs/QA/performance/bench.py prepare --scenario {demand.get('scenario')}"
        )
    if req_orders > 0:
        stock = int(dataset.get("stockPerProduct") or 0)
        products_count = len(fixtures.get("products") or [])
        if stock * max(1, products_count) < req_orders:
            errors.append(
                f"FIXTURE_EXHAUSTED: total product stock ({stock * max(1, products_count)}) < required orders ({req_orders})"
            )
    return errors


def _mint_scoped_token(jwks_url: str, *, sub: str, email: str, roles: list[str], full_name: str) -> str:
    status, data = _http_json(
        f"{jwks_url}/e2e/token",
        method="POST",
        body={
            "sub": sub,
            "email": email,
            "roles": roles,
            "user_status": "ACTIVE",
            "full_name": full_name,
            "expires_in": 14400,
        },
    )
    if status != 200 or not data.get("access_token"):
        raise RuntimeError(f"Failed to mint local JWKS token for {email}: HTTP {status} {data}")
    return str(data["access_token"])


def _measure_actual_booking_capacity(
    pg_container: str,
    pg_user: str,
    provider_ids: list[str],
    *,
    specialty: str = "AC_CLEANING_MAINTENANCE",
) -> dict[str, Any]:
    """Query actual materialized schedule_windows in provider_test for active eligible technicians.

    Never assumes every technician has the same number of usable appointment slots.
    Measure slots span days [tomorrow .. tomorrow+21] (22 days x 2 shifts = 44 slots/tech when fully scheduled).
    Warmup slots span days [tomorrow+22 .. tomorrow+26] (5 days x 2 shifts = 10 slots/tech when fully scheduled).
    """
    if not provider_ids:
        return {"eligibleTechnicians": 0, "usableMeasureSlots": 0, "usableWarmupSlots": 0, "perTechnician": []}
    now_utc = datetime.now(timezone.utc)
    base_day = datetime(now_utc.year, now_utc.month, now_utc.day, tzinfo=timezone.utc) + timedelta(days=1)
    measure_start = base_day
    measure_end = base_day + timedelta(days=22)
    warmup_start = measure_end
    warmup_end = base_day + timedelta(days=27)

    prov_in = ",".join(f"'{pid}'::uuid" for pid in provider_ids)
    sql = f"""
    SELECT
        t.id::text,
        count(*) FILTER (
            WHERE sw.status = 'AVAILABLE'
              AND sw.starts_at >= '{measure_start.isoformat()}'::timestamptz
              AND sw.ends_at <= '{measure_end.isoformat()}'::timestamptz
              AND (sw.ends_at - sw.starts_at) >= interval '2 hours'
        ) AS measure_slots,
        count(*) FILTER (
            WHERE sw.status = 'AVAILABLE'
              AND sw.starts_at >= '{warmup_start.isoformat()}'::timestamptz
              AND sw.ends_at <= '{warmup_end.isoformat()}'::timestamptz
              AND (sw.ends_at - sw.starts_at) >= interval '2 hours'
        ) AS warmup_slots
    FROM technicians t
    LEFT JOIN schedule_windows sw ON sw.technician_id = t.id
    WHERE t.provider_id IN ({prov_in})
      AND t.status = 'ACTIVE'
      AND (t.specialties::text LIKE '%{specialty}%')
    GROUP BY t.id
    ORDER BY t.id;
    """
    raw = _psql_scalar(pg_container, pg_user, "provider_test", sql)
    per_tech: list[dict[str, Any]] = []
    total_measure = 0
    total_warmup = 0
    for line in raw.splitlines():
        parts = [p.strip() for p in line.split("|")]
        if len(parts) == 3 and parts[0]:
            m_cnt = int(parts[1]) if parts[1].isdigit() else 0
            w_cnt = int(parts[2]) if parts[2].isdigit() else 0
            per_tech.append({"technicianId": parts[0], "measureSlots": m_cnt, "warmupSlots": w_cnt})
            total_measure += m_cnt
            total_warmup += w_cnt
    return {
        "eligibleTechnicians": len(per_tech),
        "usableMeasureSlots": total_measure,
        "usableWarmupSlots": total_warmup,
        "perTechnician": per_tech,
    }


def _ensure_technician_capacity(
    *,
    gateway_url: str,
    jwks_url: str,
    pg_container: str,
    pg_user: str,
    org_id: str,
    province_code: str,
    ward_code: str,
    required_measure_bookings: int,
    required_warmup_bookings: int,
    max_synthetic_techs: int = 80,
) -> dict[str, Any]:
    """Minimally and idempotently provision additional synthetic technicians under existing orgA until verified capacity suffices."""
    cap = _measure_actual_booking_capacity(pg_container, pg_user, [org_id])
    if cap["usableMeasureSlots"] >= required_measure_bookings and cap["usableWarmupSlots"] >= required_warmup_bookings:
        return cap

    owner_sub = str(uuid.uuid5(E2E_NAMESPACE, "homecare-e2e:ownerA"))
    owner_tok = _mint_scoped_token(
        jwks_url,
        sub=owner_sub,
        email="e2e-owner-a@homecare.test",
        roles=["ORGANIZATION", "PROVIDER"],
        full_name="E2E ownerA",
    )
    headers = {"Authorization": f"Bearer {owner_tok}", "X-Organization-Id": org_id}

    days_of_week = ["MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"]
    weekly_intervals = []
    for dow in days_of_week:
        weekly_intervals.append({"dayOfWeek": dow, "startTime": "08:00:00", "endTime": "12:00:00"})
        weekly_intervals.append({"dayOfWeek": dow, "startTime": "13:00:00", "endTime": "18:00:00"})
    schedule_payload = {
        "timezone": "Asia/Ho_Chi_Minh",
        "effectiveFrom": date.today().isoformat(),
        "intervals": weekly_intervals,
    }

    _, existing_resp = _http_json(
        f"{gateway_url}/api/v1/technicians?providerId={org_id}&includeInactive=true&page=1&size=200",
        headers=headers,
    )
    existing_data = (existing_resp or {}).get("data")
    existing_techs = existing_data.get("items") if isinstance(existing_data, dict) else (existing_data or [])
    by_profile = {str(t.get("profileId")): t for t in existing_techs if isinstance(t, dict) and t.get("profileId")}

    for idx in range(1, max_synthetic_techs + 1):
        if cap["usableMeasureSlots"] >= required_measure_bookings and cap["usableWarmupSlots"] >= required_warmup_bookings:
            break
        tech_key = f"k6-bench-tech-{idx:03d}"
        tech_sub = str(uuid.uuid5(BENCH_NAMESPACE, tech_key))
        tech = by_profile.get(tech_sub)
        if tech is None:
            # Ensure org membership first (idempotent)
            _http_json(
                f"{gateway_url}/api/v1/organizations/current/members",
                method="POST",
                body={"userId": tech_sub, "role": "ORG_TECHNICIAN"},
                headers=headers,
            )
            c_status, c_data = _http_json(
                f"{gateway_url}/api/v1/technicians",
                method="POST",
                body={
                    "providerId": org_id,
                    "profileId": tech_sub,
                    "fullName": f"K6 Bench Technician {idx:03d}",
                    "specialties": ["AC_CLEANING_MAINTENANCE"],
                    "experienceYears": 4,
                    "status": "ACTIVE",
                    "serviceAreaCodes": [province_code, ward_code],
                },
                headers=headers,
            )
            if c_status not in (200, 201) or not (c_data or {}).get("data", {}).get("id"):
                raise RuntimeError(f"Failed to provision synthetic technician {tech_key}: HTTP {c_status} {c_data}")
            tech = c_data["data"]
            by_profile[tech_sub] = tech

        tech_id = tech["id"]
        existing_tech_cap = next((p for p in cap["perTechnician"] if p["technicianId"] == tech_id), None)
        if existing_tech_cap and existing_tech_cap["measureSlots"] >= 40 and existing_tech_cap["warmupSlots"] >= 8:
            continue

        put_headers = dict(headers)
        try:
            get_req = urllib.request.Request(
                f"{gateway_url}/api/v1/technicians/{tech_id}/weekly-schedules",
                headers={"Accept": "application/json", **headers},
                method="GET",
            )
            with urllib.request.urlopen(get_req, timeout=15) as resp:
                etag = resp.headers.get("ETag")
                if etag:
                    put_headers["If-Match"] = etag
        except urllib.error.HTTPError:
            pass

        s_status, s_data = _http_json(
            f"{gateway_url}/api/v1/technicians/{tech_id}/weekly-schedules",
            method="PUT",
            body=schedule_payload,
            headers=put_headers,
        )
        if s_status not in (200, 201):
            raise RuntimeError(f"Failed to set weekly schedule for {tech_key} ({tech_id}): HTTP {s_status} {s_data}")

        # Re-measure actual usable windows from DB (never assume fixed slot count per tech)
        cap = _measure_actual_booking_capacity(pg_container, pg_user, [org_id])

    return cap


def cmd_prepare(args: argparse.Namespace) -> int:
    gw = DEFAULT_TEST_CFG["gateway_url"]
    jwks = DEFAULT_TEST_CFG["jwks_url"]
    pg = DEFAULT_TEST_CFG["pg_container"]
    pg_user = DEFAULT_TEST_CFG["pg_user"]
    _verify_test_pg_identity(pg, pg_user)

    demand = calculate_workload_demand(
        args.scenario,
        "compose-test",
        rate=args.rate,
        duration=args.duration,
        warmup=args.warmup,
        safety_margin=args.safety_margin,
    )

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

    _, cat_res = _http_json(f"{gw}/api/v1/service-categories")
    _, svc_res = _http_json(f"{gw}/api/v1/services?size=50")
    _, prod_res = _http_json(f"{gw}/api/v1/products?size=50")
    _, prov_res = _http_json(f"{gw}/api/v1/providers?size=50")

    categories = [{"code": c["code"], "name": c.get("name", "")} for c in ((cat_res or {}).get("data") or [])]
    svc_items = ((svc_res or {}).get("data") or {}).get("items") or []
    manifest_path = PERF_DIR / "reports" / "e2e-seed-manifest.local.json"
    manifest: dict[str, Any] = {}
    seeded_service_ids: set[str] = set()
    if manifest_path.is_file():
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            for v in (manifest.get("serviceOfferings") or {}).values():
                if isinstance(v, dict) and v.get("id"):
                    seeded_service_ids.add(str(v["id"]))
        except Exception:
            manifest = {}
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

    # Provision minimal synthetic technician capacity for the target workload
    org_a = (manifest.get("organizations") or {}).get("orgA") or {}
    primary_org_id = str(org_a.get("id") or services[0].get("providerId") or "")
    province_code = str(org_a.get("provinceCode") or "79")
    ward_code_org = str(org_a.get("wardCode") or "26734")
    if primary_org_id and (demand["requiredMeasureBookings"] > 0 or demand["requiredWarmupBookings"] > 0):
        booking_capacity = _ensure_technician_capacity(
            gateway_url=gw,
            jwks_url=jwks,
            pg_container=pg,
            pg_user=pg_user,
            org_id=primary_org_id,
            province_code=province_code,
            ward_code=ward_code_org,
            required_measure_bookings=int(demand["requiredMeasureBookings"]),
            required_warmup_bookings=int(demand["requiredWarmupBookings"]),
        )
    else:
        provider_ids = sorted({str(s["providerId"]) for s in services if s.get("providerId")})
        booking_capacity = _measure_actual_booking_capacity(pg, pg_user, provider_ids)

    _psql_scalar(
        pg,
        pg_user,
        "commerce_test",
        f"UPDATE inventories SET available_qty = {int(args.stock)}, reserved_qty = 0;",
    )
    # Refresh schedule_windows baseline snapshot AFTER all synthetic technicians are provisioned
    _psql_scalar(
        pg,
        pg_user,
        "provider_test",
        "DROP TABLE IF EXISTS _bench_schedule_windows_baseline; CREATE TABLE _bench_schedule_windows_baseline AS TABLE schedule_windows;",
    )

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

    fp_source = json.dumps(
        {
            "customers": sorted(c["sub"] for c in customers),
            "services": sorted(str(s["id"]) for s in services),
            "products": sorted(str(p["id"]) for p in products),
            "eligibleTechnicians": booking_capacity["eligibleTechnicians"],
            "usableMeasureSlots": booking_capacity["usableMeasureSlots"],
            "usableWarmupSlots": booking_capacity["usableWarmupSlots"],
            "stockPerProduct": int(args.stock),
        },
        sort_keys=True,
    )
    dataset_fingerprint = hashlib.sha256(fp_source.encode("utf-8")).hexdigest()[:16]

    fixtures = {
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "environment": "test",
        "datasetFingerprint": dataset_fingerprint,
        "plannedWorkload": demand,
        "bookingCapacity": {
            "eligibleTechnicians": booking_capacity["eligibleTechnicians"],
            "usableMeasureSlots": booking_capacity["usableMeasureSlots"],
            "usableWarmupSlots": booking_capacity["usableWarmupSlots"],
        },
        "dataset": {
            "customers": len(customers),
            "services": len(services),
            "products": len(products),
            "providers": len(providers),
            "categories": len(categories),
            "eligibleTechnicians": booking_capacity["eligibleTechnicians"],
            "usableMeasureSlots": booking_capacity["usableMeasureSlots"],
            "usableWarmupSlots": booking_capacity["usableWarmupSlots"],
            "stockPerProduct": int(args.stock),
        },
        "customers": customers,
        "services": services,
        "products": products,
        "providers": providers,
        "categories": categories,
    }
    cap_errors = validate_fixture_capacity(fixtures, demand)
    if cap_errors:
        for e in cap_errors:
            print(f"FAIL: {e}", file=sys.stderr)
        return 1

    out_path = Path(args.output)
    out_path.write_text(json.dumps(fixtures, indent=2), encoding="utf-8")
    print(f"PASS: prepared {out_path} (fingerprint={dataset_fingerprint}, dataset={fixtures['dataset']})")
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
    """Non-destructive preflight followed by strict, verified reset of postgres-test, redis-test DB /1, and rabbitmq-test vhost test."""
    pg = DEFAULT_TEST_CFG["pg_container"]
    pg_user = DEFAULT_TEST_CFG["pg_user"]
    redis_c = DEFAULT_TEST_CFG["redis_container"]
    redis_db = DEFAULT_TEST_CFG["redis_db"]
    rmq_c = DEFAULT_TEST_CFG["rabbitmq_container"]
    vhost = DEFAULT_TEST_CFG["rabbitmq_vhost"]

    preflight_errors = validate_reset_infrastructure(
        pg_container=pg,
        pg_user=pg_user,
        redis_container=redis_c,
        redis_db=redis_db,
        rmq_container=rmq_c,
        rmq_vhost=vhost,
    )
    if preflight_errors:
        return {
            "passed": False,
            "aborted_before_mutation": True,
            "checks": {},
            "errors": preflight_errors,
        }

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

    # Stop immediately on PostgreSQL failure — do not proceed to mutate Redis/RabbitMQ
    if errors:
        return {"passed": False, "aborted_before_mutation": False, "checks": checks, "errors": errors}

    # Strict Redis FLUSHDB + DBSIZE verification
    flush = _run(["docker", "exec", redis_c, "redis-cli", "-n", redis_db, "FLUSHDB"], check=False)
    if flush.returncode != 0:
        errors.append(f"Redis FLUSHDB failed (rc={flush.returncode}): {flush.stderr.strip()}")
    else:
        dbsize = _run(["docker", "exec", redis_c, "redis-cli", "-n", redis_db, "DBSIZE"], check=False)
        if dbsize.returncode != 0:
            errors.append(f"Redis DBSIZE check failed (rc={dbsize.returncode}): {dbsize.stderr.strip()}")
        else:
            sz_str = dbsize.stdout.strip().split()[-1] if dbsize.stdout.strip() else "-1"
            sz = int(sz_str) if sz_str.isdigit() else -1
            checks["redis_dbsize"] = sz
            if sz != 0:
                errors.append(f"Redis DB /{redis_db} not empty after FLUSHDB (dbsize={sz})")

    # Strict RabbitMQ purge + ready-message verification
    q_proc = _run(["docker", "exec", rmq_c, "rabbitmqctl", "list_queues", "-p", vhost, "-q", "--no-table-headers", "name"], check=False)
    if q_proc.returncode != 0:
        errors.append(f"RabbitMQ list_queues failed (rc={q_proc.returncode}): {q_proc.stderr.strip()}")
    else:
        queues = [line.strip() for line in q_proc.stdout.splitlines() if line.strip()]
        for q in queues:
            p_res = _run(["docker", "exec", rmq_c, "rabbitmqctl", "purge_queue", "-p", vhost, q], check=False)
            if p_res.returncode != 0:
                errors.append(f"RabbitMQ purge_queue '{q}' failed (rc={p_res.returncode}): {p_res.stderr.strip()}")
        rem_proc = _run(["docker", "exec", rmq_c, "rabbitmqctl", "list_queues", "-p", vhost, "-q", "--no-table-headers", "name", "messages_ready"], check=False)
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

    return {"passed": len(errors) == 0, "aborted_before_mutation": False, "checks": checks, "errors": errors}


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


def analyze_breakpoint_csv(csv_path: Path, stages: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Parse k6 CSV time-series output into stage-level breakpoint evidence (never infer from aggregate)."""
    if not csv_path.is_file() or not stages:
        return None
    measure_samples: list[tuple[float, str, float]] = []
    min_ts: float | None = None
    with csv_path.open("r", encoding="utf-8", errors="replace", newline="") as f:
        reader = csv.DictReader(f)
        for row in reader:
            m_name = row.get("metric_name", "")
            if m_name not in ("http_req_duration", "http_req_failed", "hc_infra_errors"):
                continue
            extra = row.get("extra_tags") or ""
            if "phase=measure" not in extra:
                continue
            try:
                ts = float(row["timestamp"])
                val = float(row["metric_value"])
            except (KeyError, ValueError, TypeError):
                continue
            if min_ts is None or ts < min_ts:
                min_ts = ts
            measure_samples.append((ts, m_name, val))
    if min_ts is None or not measure_samples:
        return None

    stage_results: list[dict[str, Any]] = []
    last_ok_rps: int | None = None
    first_fail_rps: int | None = None
    first_degradation: dict[str, Any] | None = None

    for st in stages:
        s_start = float(st.get("startSec", 0))
        s_end = float(st.get("endSec", s_start + float(st.get("durationSec", 0))))
        durations: list[float] = []
        fail_vals: list[float] = []
        for ts, m_name, val in measure_samples:
            rel = ts - min_ts
            if s_start <= rel < s_end:
                if m_name == "http_req_duration":
                    durations.append(val)
                elif m_name == "http_req_failed":
                    fail_vals.append(val)
        if not durations:
            continue
        durations.sort()
        p95_idx = min(len(durations) - 1, max(0, int(round(0.95 * (len(durations) - 1)))))
        p95_ms = round(durations[p95_idx], 2)
        err_rate = round(sum(fail_vals) / len(fail_vals), 4) if fail_vals else 0.0
        dur_sec = max(1.0, s_end - s_start)
        achieved_rps = round(len(durations) / dur_sec, 2)
        target_rps = int(st.get("targetRate", 0))
        stage_ok = p95_ms < 1000.0 and err_rate < 0.05
        entry = {
            "stage": st.get("stage"),
            "targetRps": target_rps,
            "achievedRps": achieved_rps,
            "samples": len(durations),
            "p95Ms": p95_ms,
            "errorRate": err_rate,
            "passed": stage_ok,
        }
        stage_results.append(entry)
        if stage_ok:
            if first_fail_rps is None:
                last_ok_rps = target_rps
        else:
            if first_fail_rps is None:
                first_fail_rps = target_rps
                first_degradation = entry

    return {
        "lastSuccessfulTargetRps": last_ok_rps,
        "firstFailedTargetRps": first_fail_rps,
        "firstSustainedDegradation": first_degradation,
        "stages": stage_results,
    }


def classify_k6_run(
    scenario: str,
    exit_code: int,
    metrics: dict[str, Any] | None,
    *,
    stage_analysis: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Distinguish execution errors, auth failures, fixture exhaustion, infra failures, and valid breakpoint crossings."""
    is_breakpoint = scenario in BREAKPOINT_SCENARIOS
    if metrics is None:
        return {
            "status": "EXECUTION_ERROR",
            "slo_passed": False,
            "http_success": False,
            "exit_ok": False,
            "violated_thresholds": [],
            "failure_cause": "Missing or invalid k6 summary export",
        }

    thresholds = metrics.get("thresholds") or {}
    violated = sorted(k for k, ok in thresholds.items() if not ok)
    infra_ratio = metrics.get("infra_error_ratio")
    auth_ratio = metrics.get("auth_error_ratio")
    fixture_exhausted = int(metrics.get("fixture_exhausted") or 0)
    failure_ratio = float(metrics.get("failure_ratio") or 0.0)
    http_success = failure_ratio == 0.0 and (infra_ratio in (None, 0.0)) and (auth_ratio in (None, 0.0))

    if exit_code == 0:
        return {
            "status": "PASSED",
            "slo_passed": True,
            "http_success": http_success,
            "exit_ok": True,
            "violated_thresholds": [],
            "failure_cause": None,
        }

    if exit_code != 99:
        return {
            "status": "EXECUTION_ERROR",
            "slo_passed": False,
            "http_success": http_success,
            "exit_ok": False,
            "violated_thresholds": violated,
            "failure_cause": f"k6 exited with non-threshold code {exit_code}",
        }

    # Exit code 99 -> threshold violation: inspect actual root cause
    if auth_ratio is not None and auth_ratio > 0.0:
        return {
            "status": "AUTH_FAILED",
            "slo_passed": False,
            "http_success": False,
            "exit_ok": False,
            "violated_thresholds": violated,
            "failure_cause": f"Authentication/authorization failures detected (auth_error_ratio={auth_ratio:.4f})",
        }

    latency_violated = any(k.startswith("http_req_duration") for k in violated)
    if fixture_exhausted > 0 and not latency_violated:
        return {
            "status": "FIXTURE_EXHAUSTED",
            "slo_passed": False,
            "http_success": False,
            "exit_ok": False,
            "violated_thresholds": violated,
            "failure_cause": f"Fixture exhaustion detected ({fixture_exhausted} 409 capacity rejections)",
        }

    if is_breakpoint:
        catastrophic_infra = (infra_ratio is not None and infra_ratio >= 0.50) or failure_ratio >= 0.50
        if catastrophic_infra:
            return {
                "status": "INFRA_FAILED",
                "slo_passed": False,
                "http_success": False,
                "exit_ok": False,
                "violated_thresholds": violated,
                "failure_cause": f"Catastrophic infrastructure failure (failure_ratio={failure_ratio:.4f}, infra_error_ratio={infra_ratio})",
                "breakpoint_analysis": stage_analysis,
            }
        if not violated:
            return {
                "status": "EXECUTION_ERROR",
                "slo_passed": False,
                "http_success": http_success,
                "exit_ok": False,
                "violated_thresholds": [],
                "failure_cause": "k6 exited 99 without any recorded violated threshold",
            }
        if fixture_exhausted > 0:
            return {
                "status": "FIXTURE_EXHAUSTED",
                "slo_passed": False,
                "http_success": False,
                "exit_ok": False,
                "violated_thresholds": violated,
                "failure_cause": f"Breakpoint contaminated by fixture exhaustion ({fixture_exhausted} capacity rejections)",
                "breakpoint_analysis": stage_analysis,
            }
        cause = "Latency SLO crossed" if latency_violated else f"Overload thresholds crossed ({', '.join(violated)})"
        return {
            "status": "BREAKPOINT_REACHED",
            "slo_passed": False,
            "http_success": http_success,
            "exit_ok": True,
            "violated_thresholds": violated,
            "failure_cause": cause,
            "breakpoint_analysis": stage_analysis,
        }

    return {
        "status": "THRESHOLD_FAILED",
        "slo_passed": False,
        "http_success": http_success,
        "exit_ok": False,
        "violated_thresholds": violated,
        "failure_cause": f"Required thresholds violated: {', '.join(violated) or 'unknown'}",
    }


def build_k6_command(
    *,
    runner: str,
    k6_image: str,
    out_dir: Path,
    run_index: int,
    env_vars: dict[str, str],
    emit_csv: bool = False,
) -> tuple[list[str], dict[str, str] | None]:
    """Build identical workload command + env for --runner docker and --runner native."""
    summary_name = f"run-{run_index}.json"
    csv_name = f"run-{run_index}.csv"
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
        ]
        if emit_csv:
            cmd.extend(["--out", f"csv=/out/{csv_name}"])
        cmd.append("/perf/run.js")
        return cmd, None
    if runner == "native":
        cmd = [
            "k6", "run", "--no-color", "--quiet",
            "--summary-export", str(out_dir / summary_name),
        ]
        if emit_csv:
            cmd.extend(["--out", f"csv={out_dir / csv_name}"])
        cmd.append(str(PERF_DIR / "run.js"))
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
    requested_runs: int | None = None,
    aborted: bool = False,
    abort_reason: str | None = None,
    failed_reset: dict[str, Any] | None = None,
    dataset_info: dict[str, Any] | None = None,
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
        "booking_attempts",
        "bookings_created",
        "orders_created",
        "infra_error_ratio",
        "business_rejection_ratio",
        "rate_limited_ratio",
        "auth_error_ratio",
        "fixture_exhausted",
    ]
    valid_metrics = [r["metrics"] for r in run_records if r.get("metrics")]
    median = {k: _median_optional([m.get(k) for m in valid_metrics]) for k in metric_keys} if valid_metrics else {}

    req_runs = int(requested_runs) if requested_runs is not None else len(run_records)
    completed_runs = len(run_records)
    is_aborted = bool(aborted) or bool(abort_reason) or (completed_runs < req_runs)

    all_integrity_ok = all(r["integrity"]["passed"] for r in run_records if r.get("integrity") is not None)
    has_integrity = any(r.get("integrity") is not None for r in run_records)
    all_slo_ok = (not is_aborted) and bool(run_records) and all(r.get("slo_passed") for r in run_records)
    all_http_ok = (not is_aborted) and bool(run_records) and all(r.get("http_success") for r in run_records)
    all_exit_ok = (not is_aborted) and bool(run_records) and all(r.get("exit_ok") for r in run_records)
    overall_passed = (not is_aborted) and (completed_runs == req_runs) and all_exit_ok and (all_integrity_ok if has_integrity else True)
    final_status = "ABORTED" if is_aborted else ("PASS" if overall_passed else "FAIL")

    machine = _collect_machine_specs()
    bundle = {
        "scenario": scenario,
        "target": target,
        "k6Version": k6_version,
        "requestedRuns": req_runs,
        "completedRuns": completed_runs,
        "runCount": completed_runs,
        "aborted": is_aborted,
        "abortReason": abort_reason,
        "status": final_status,
        "overallPassed": overall_passed,
        "allSloPassed": all_slo_ok,
        "allHttpSuccess": all_http_ok,
        "allIntegrityPassed": all_integrity_ok if has_integrity else None,
        "failedReset": failed_reset,
        "dataset": dataset_info or {},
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
        writer.writerow(["median", "", "", final_status, all_slo_ok, all_http_ok, all_integrity_ok if has_integrity else "", *[median.get(k, "") for k in metric_keys]])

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
        f"- **Runs:** `{completed_runs}/{req_runs}` (`aborted={is_aborted}`)",
        f"- **Overall Verdict:** `{final_status}` (`overallPassed={overall_passed}`, HTTP Success: `{all_http_ok}`, SLO Compliance: `{all_slo_ok}`, Integrity: `{all_integrity_ok if has_integrity else 'N/A'}`)",
    ]
    if abort_reason:
        md_lines.append(f"- **Abort Reason:** `{abort_reason}`")
    if dataset_info:
        md_lines.append(f"- **Dataset:** `{json.dumps(dataset_info, sort_keys=True)}`")
    md_lines.extend([
        "",
        "## Per-Run Breakdown (`{phase:measure}`)",
        "",
        "| Run | Exit | Status | HTTP OK | SLO OK | Integrity | Reqs | Read / Booking / Order | P50 / P95 / P99 (ms) | Dropped |",
        "| --- | ---: | --- | :---: | :---: | :---: | ---: | --- | --- | ---: |",
    ])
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

    abort_html = f"<p><strong>Abort Reason:</strong> {html_lib.escape(abort_reason)}</p>" if abort_reason else ""
    html_doc = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>HomeCare Benchmark — {html_lib.escape(scenario)}</title>
<style>body{{font-family:system-ui,sans-serif;max-width:1080px;margin:2rem auto;padding:0 1rem}}table{{border-collapse:collapse;width:100%}}th,td{{border:1px solid #ddd;padding:8px;text-align:right}}th:first-child,td:first-child{{text-align:left}}</style>
</head><body><h1>HomeCare Benchmark — {html_lib.escape(scenario)} ({html_lib.escape(target)})</h1>
<p>Git SHA: <code>{html_lib.escape(str(machine['gitSha']))}</code> | k6: <code>{html_lib.escape(k6_version)}</code> | Runs: <code>{completed_runs}/{req_runs}</code> | Verdict: <strong>{final_status}</strong></p>
{abort_html}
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
    is_breakpoint = args.scenario in BREAKPOINT_SCENARIOS
    pf_args = argparse.Namespace(target=args.target, allow_writes=is_write, require_quota_disabled=not args.allow_quota)
    if cmd_preflight(pf_args) != 0:
        return 1

    demand = calculate_workload_demand(
        args.scenario,
        args.target,
        rate=args.rate,
        duration=args.duration,
        warmup=args.warmup,
        safety_margin=getattr(args, "safety_margin", 1.25),
    )

    dataset_info: dict[str, Any] = {}
    if is_write:
        fixtures_path = Path(getattr(args, "fixtures", None) or (PERF_DIR / "fixtures.local.json"))
        if not fixtures_path.is_file():
            print(f"FAIL: BLOCKED — fixtures file not found at {fixtures_path}. Run bench.py prepare first.", file=sys.stderr)
            return 1
        fixtures = json.loads(fixtures_path.read_text(encoding="utf-8"))
        cap_errors = validate_fixture_capacity(fixtures, demand)
        if cap_errors:
            for e in cap_errors:
                print(f"FAIL: {e}", file=sys.stderr)
            return 1
        dataset_info = {
            "fingerprint": fixtures.get("datasetFingerprint"),
            **(fixtures.get("dataset") or {}),
            "plannedDemand": {
                "requiredMeasureBookings": demand["requiredMeasureBookings"],
                "requiredWarmupBookings": demand["requiredWarmupBookings"],
                "requiredOrders": demand["requiredOrders"],
                "safetyMargin": demand["safetyMargin"],
            },
        }

    batch_id = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6]
    out_dir = PERF_DIR / "reports" / f"{args.target}-{args.scenario}-{batch_id}"
    out_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(out_dir, 0o777)
    except OSError:
        pass

    k6_version = _detect_k6_version(args.runner, args.k6_image)
    git_sha = _run(["git", "rev-parse", "--short", "HEAD"], check=False).stdout.strip() or "unknown"
    requested_runs = int(args.runs)
    run_records: list[dict[str, Any]] = []
    abort_reason: str | None = None
    failed_reset: dict[str, Any] | None = None

    for idx in range(1, requested_runs + 1):
        run_id = f"{batch_id}-r{idx}"
        reset_result: dict[str, Any] | None = None
        if is_write and args.reset_between_runs and args.target == "compose-test":
            reset_result = perform_reset(stock=100000)
            if not reset_result["passed"]:
                failed_reset = {"beforeRun": idx, **reset_result}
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
            emit_csv=is_breakpoint,
        )
        print(f"=== Running {args.scenario} ({idx}/{requested_runs}) against {args.target} via {args.runner} ===")
        proc = _run(cmd, check=False, capture=False, env=proc_env)
        summary_file = out_dir / f"run-{idx}.json"
        csv_file = out_dir / f"run-{idx}.csv"
        metrics = extract_run(summary_file) if summary_file.exists() else None
        stage_analysis = analyze_breakpoint_csv(csv_file, demand.get("stages") or []) if is_breakpoint and csv_file.exists() else None
        verdict = classify_k6_run(args.scenario, proc.returncode, metrics, stage_analysis=stage_analysis)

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

        if verdict["status"] in ("EXECUTION_ERROR", "AUTH_FAILED", "FIXTURE_EXHAUSTED"):
            abort_reason = f"{verdict['status']} on run-{idx}: {verdict.get('failure_cause')}"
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
        requested_runs=requested_runs,
        aborted=abort_reason is not None,
        abort_reason=abort_reason,
        failed_reset=failed_reset,
        dataset_info=dataset_info,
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
    p_prep.add_argument("--scenario", default="mixed_rw")
    p_prep.add_argument("--rate", type=int, default=None)
    p_prep.add_argument("--duration", default=None)
    p_prep.add_argument("--warmup", default=None)
    p_prep.add_argument("--safety-margin", type=float, default=1.25)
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
    p_run.add_argument("--safety-margin", type=float, default=1.25)
    p_run.add_argument("--fixtures", default=str(PERF_DIR / "fixtures.local.json"))
    p_run.add_argument("--reset-between-runs", action="store_true")
    p_run.add_argument("--allow-quota", action="store_true")
    p_run.add_argument("--runner", choices=["docker", "native"], default="docker")
    p_run.add_argument("--k6-image", default=PINNED_K6_IMAGE)
    p_run.set_defaults(func=cmd_run)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
