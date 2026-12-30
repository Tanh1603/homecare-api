#!/usr/bin/env python3
"""Idempotent DEV/demo dataset provisioner for HomeCare.

Architecture (3 logical environments only: DEV, TEST, PROD):
- DEV: uses REAL approved DEV Supabase Auth accounts (Admin API + password sign-in).
  Never configures or trusts fake TEST `/e2e/token` JWTs on DEV.
- TEST: uses local JWKS (`/e2e/token`) ONLY against isolated `homecare-e2e` (`:18080`/`:18090`).
- PROD: strictly forbidden.

Guarantees:
- Explicit target validation (environment, host, port, issuer, runtime identity).
- Manifest binding: refuses to reuse a manifest from a different environment/gateway/issuer.
- Non-destructive & crash-recoverable: resumes missing inventory init, offering coverage/publish/active,
  and device warranty/schedule/care-history without duplicating or replenishing consumed inventory.
- Zero broad exception swallowing: unexpected Gateway errors fail loudly.
"""

from __future__ import annotations

import base64
import json
import os
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from collections.abc import Callable
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urlparse

API_ROOT = Path(__file__).resolve().parents[2]
E2E_SCRIPTS_DIR = API_ROOT / "e2e" / "scripts"
SEED_SCRIPTS_DIR = Path(__file__).resolve().parent
for _dir in (E2E_SCRIPTS_DIR, SEED_SCRIPTS_DIR):
    if str(_dir) not in sys.path:
        sys.path.insert(0, str(_dir))

from e2e_seed import E2EClient, GatewayHttpError, _items  # noqa: E402
from validate_catalog import (  # noqa: E402
    EXTERNAL_VERIFIED_STATUSES,
    PERMITTED_EXTERNAL_IMAGE_RIGHTS,
    validate_external_image_url,
    validate_business_seed,
    validate_catalog_snapshot,
)


def load_verified_catalog_bundle(
    catalog_snapshot_path: Path | None,
) -> tuple[dict[str, str], dict[str, str], dict[str, dict[str, Any]]]:
    """Load verified model URLs, verified part URLs, and catalog model metadata."""
    if catalog_snapshot_path is None or not catalog_snapshot_path.exists():
        return {}, {}, {}
    snap = json.loads(catalog_snapshot_path.read_text(encoding="utf-8"))
    model_urls: dict[str, str] = {}
    models_by_key: dict[str, dict[str, Any]] = {}
    for model in snap.get("models", []) or []:
        key = str(model.get("key") or "").strip()
        if not key:
            continue
        models_by_key[key] = model
        url = model.get("imageUrl")
        if (
            isinstance(url, str)
            and url.strip()
            and model.get("imageVerificationStatus") in EXTERNAL_VERIFIED_STATUSES
            and model.get("imageUsageRights") in PERMITTED_EXTERNAL_IMAGE_RIGHTS
            and not validate_external_image_url(url)
        ):
            model_urls[key] = url

    part_urls: dict[str, str] = {}
    for ref, entry in (snap.get("partImages") or {}).items():
        if not isinstance(entry, dict):
            continue
        url = entry.get("imageUrl")
        if (
            isinstance(url, str)
            and url.strip()
            and entry.get("imageVerificationStatus") in EXTERNAL_VERIFIED_STATUSES
            and entry.get("imageUsageRights") in PERMITTED_EXTERNAL_IMAGE_RIGHTS
            and not validate_external_image_url(url)
        ):
            part_urls[str(ref)] = url
    return model_urls, part_urls, models_by_key


def load_verified_catalog_image_urls(catalog_snapshot_path: Path | None) -> dict[str, str]:
    """Load strictly verified, permitted, <=255-char HTTPS external image URLs keyed by catalogModelKey."""
    model_urls, _, _ = load_verified_catalog_bundle(catalog_snapshot_path)
    return model_urls


def demo_service_scope(offer: dict[str, Any]) -> dict[str, str]:
    if not offer.get("serviceRef"):
        return {}
    if offer["priceType"] == "QUOTE_REQUIRED":
        included = "Khảo sát hiện trạng, xác định hạng mục cần xử lý và gửi báo giá để khách duyệt."
        excluded = "Phí khảo sát chưa bao gồm công sửa chữa và linh kiện theo báo giá."
    elif offer.get("category") == "AC_CLEANING_MAINTENANCE":
        included = f"{offer['name']}. Kiểm tra vận hành và bàn giao sau vệ sinh."
        excluded = "Không bao gồm nạp gas, sửa bo mạch hoặc thay linh kiện."
    else:
        included = f"{offer['name']}. Kiểm tra kết quả cùng khách hàng trước khi bàn giao."
        excluded = "Công việc ngoài gói chỉ được thực hiện sau khi khách đồng ý chi phí bổ sung."
    return {"includedWork": included, "excludedWork": excluded}


def load_verified_service_image_urls(catalog_snapshot_path: Path | None) -> dict[str, str]:
    """Load verified, permitted external HTTPS image URLs keyed by service category code."""
    if catalog_snapshot_path is None or not catalog_snapshot_path.exists():
        return {}
    snap = json.loads(catalog_snapshot_path.read_text(encoding="utf-8"))
    service_urls: dict[str, str] = {}
    for code, entry in (snap.get("serviceImages") or {}).items():
        if not isinstance(entry, dict):
            continue
        url = entry.get("imageUrl") or entry.get("sourceImageUrl")
        rights = entry.get("usageRights") or entry.get("imageUsageRights")
        status = entry.get("verificationStatus") or entry.get("imageVerificationStatus")
        if (
            isinstance(url, str)
            and url.strip()
            and status in EXTERNAL_VERIFIED_STATUSES
            and rights in PERMITTED_EXTERNAL_IMAGE_RIGHTS
            and not validate_external_image_url(url.strip())
        ):
            service_urls[str(code)] = url.strip()
    return service_urls

DEMO_NAMESPACE = uuid.UUID("c19a7e40-8b2d-4f6a-9d1e-5a3c7b9f2e40")
APPROVED_LOOPBACK_HOSTS = {"127.0.0.1", "localhost"}
TEST_GATEWAY_PORTS = {18080}
TEST_JWKS_PORTS = {18090}
DEV_GATEWAY_PORTS = {8080}


class DevAuthBlockedError(RuntimeError):
    """Raised when DEV Supabase Auth credentials are missing (explicitly BLOCKED, never faked)."""


@dataclass(frozen=True)
class TargetConfig:
    target_env: str
    gateway_url: str
    auth_mode: str  # "supabase-dev" | "local-jwks"
    auth_issuer: str
    runtime_identity: str
    jwks_url: str | None = None
    supabase_url: str | None = None
    approved_supabase_project_ref: str | None = None
    supabase_publishable_key: str | None = None
    supabase_secret_key: str | None = None
    supabase_anon_key: str | None = None
    supabase_service_role_key: str | None = None
    dev_user_password: str | None = None

    @property
    def effective_publishable_key(self) -> str | None:
        return (self.supabase_publishable_key or "").strip() or (
            self.supabase_anon_key or ""
        ).strip() or None

    @property
    def effective_secret_key(self) -> str | None:
        return (self.supabase_secret_key or "").strip() or (
            self.supabase_service_role_key or ""
        ).strip() or None

    def binding(self) -> dict[str, str]:
        data = {
            "environment": self.target_env,
            "gatewayUrl": self.gateway_url.rstrip("/"),
            "authMode": self.auth_mode,
            "authIssuer": self.auth_issuer.rstrip("/"),
            "runtimeIdentity": self.runtime_identity,
        }
        if self.approved_supabase_project_ref:
            data["supabaseProjectRef"] = self.approved_supabase_project_ref
        return data


def emit_progress(phase: str, message: str, **metrics: Any) -> None:
    """Emit flushed, non-secret progress output so operators never see a frozen terminal."""
    suffix = (
        " | " + " ".join(f"{k}={v}" for k, v in metrics.items() if v is not None)
        if metrics
        else ""
    )
    print(f"[SEED] {phase}: {message}{suffix}", flush=True)


def atomic_write_json(path: Path, payload: dict[str, Any]) -> None:
    """Atomically write JSON manifest via temp file + os.replace to prevent partial writes."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f".{path.name}.tmp.{os.getpid()}")
    tmp_path.write_text(
        json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    os.replace(tmp_path, path)


def _check_not_prod(label: str, url_or_host: str) -> None:
    lower = (url_or_host or "").lower()
    if "prod" in lower or "production" in lower:
        raise RuntimeError(f"Refused: {label} '{url_or_host}' looks like PROD.")


def validate_target_config(
    cfg: TargetConfig, *, env_map: dict[str, str] | None = None
) -> None:
    """Strictly validate environment, Gateway host/port, Auth issuer/mode, and DEV approval."""
    env_lookup = env_map if env_map is not None else dict(os.environ)
    env_upper = (cfg.target_env or "").strip().upper()
    if env_upper not in {"DEV", "TEST"}:
        raise RuntimeError(
            f"Refused: SEED_TARGET_ENV must be DEV or TEST (got '{cfg.target_env}'). PROD is forbidden."
        )

    _check_not_prod("Gateway", cfg.gateway_url)
    _check_not_prod("Auth issuer", cfg.auth_issuer)
    _check_not_prod("Runtime identity", cfg.runtime_identity)

    gw = urlparse(cfg.gateway_url)
    gw_host = (gw.hostname or "").lower()
    gw_port = gw.port
    if gw_host not in APPROVED_LOOPBACK_HOSTS:
        raise RuntimeError(
            f"Refused: Gateway host '{gw_host}' is not an approved loopback host ({sorted(APPROVED_LOOPBACK_HOSTS)})."
        )

    if env_upper == "DEV":
        if env_lookup.get("HOMECARE_DEV_SEED_APPROVED", "").lower() != "true":
            raise RuntimeError(
                "Refused: Targeting DEV requires explicit HOMECARE_DEV_SEED_APPROVED=true. "
                "DEV seed is non-destructive and never auto-deletes existing DEV data."
            )
        if gw_port not in DEV_GATEWAY_PORTS:
            raise RuntimeError(
                f"Refused: DEV Gateway port must be in {sorted(DEV_GATEWAY_PORTS)} (got {gw_port}). "
                "Mismatched DEV/TEST target rejected."
            )
        if cfg.auth_mode != "supabase-dev":
            raise RuntimeError(
                f"Refused: DEV requires auth_mode='supabase-dev' (got '{cfg.auth_mode}'). "
                "DEV must never trust fake TEST `/e2e/token` JWTs."
            )
        if cfg.jwks_url:
            raise RuntimeError(
                "Refused: DEV target must not configure local TEST jwks_url."
            )
        missing = [
            name
            for name, val in (
                ("DEV_APPROVED_SUPABASE_PROJECT_REF", cfg.approved_supabase_project_ref),
                ("DEV_SUPABASE_URL/SUPABASE_URL", cfg.supabase_url),
                (
                    "DEV_SUPABASE_PUBLISHABLE_KEY/DEV_SUPABASE_ANON_KEY/SUPABASE_PUBLISHABLE_KEY",
                    cfg.effective_publishable_key,
                ),
                (
                    "DEV_SUPABASE_SECRET_KEY/DEV_SUPABASE_SERVICE_ROLE_KEY/SUPABASE_SECRET_KEY",
                    cfg.effective_secret_key,
                ),
                ("DEV_DEMO_USER_PASSWORD", cfg.dev_user_password),
            )
            if not (val or "").strip()
        ]
        if missing:
            raise DevAuthBlockedError(
                f"DEV SEED BLOCKED: Missing real DEV Supabase Auth credentials ({', '.join(missing)}). "
                "Will not fall back to fake TEST tokens."
            )
        approved_ref = (cfg.approved_supabase_project_ref or "").strip().lower()
        _check_not_prod("DEV_APPROVED_SUPABASE_PROJECT_REF", approved_ref)
        sb = urlparse(cfg.supabase_url or "")
        sb_host = (sb.hostname or "").lower()
        _check_not_prod("DEV_SUPABASE_URL", sb_host)
        expected_sb_host = f"{approved_ref}.supabase.co"
        if sb.scheme != "https" or sb_host != expected_sb_host:
            raise RuntimeError(
                f"Refused: DEV_SUPABASE_URL host '{sb_host}' does not match approved DEV Supabase project '{expected_sb_host}'."
            )
        expected_issuer = f"https://{expected_sb_host}/auth/v1"
        if cfg.auth_issuer.rstrip("/") != expected_issuer:
            raise RuntimeError(
                f"Refused: DEV authIssuer '{cfg.auth_issuer}' does not match approved DEV issuer '{expected_issuer}'."
            )
    else:  # TEST
        if gw_port not in TEST_GATEWAY_PORTS:
            raise RuntimeError(
                f"Refused: TEST Gateway port must be in {sorted(TEST_GATEWAY_PORTS)} (got {gw_port}). "
                "Mismatched DEV/TEST target rejected."
            )
        if cfg.auth_mode != "local-jwks":
            raise RuntimeError(
                f"Refused: TEST seed requires auth_mode='local-jwks' (got '{cfg.auth_mode}')."
            )
        jwks = urlparse(cfg.jwks_url or "")
        jwks_host = (jwks.hostname or "").lower()
        if jwks_host not in APPROVED_LOOPBACK_HOSTS or jwks.port not in TEST_JWKS_PORTS:
            raise RuntimeError(
                f"Refused: TEST jwks_url must be loopback on port {sorted(TEST_JWKS_PORTS)} (got '{cfg.jwks_url}')."
            )
        if "supabase.co" in (cfg.auth_issuer or "").lower():
            raise RuntimeError("Refused: TEST target must not use a Supabase issuer.")


def validate_manifest_binding(
    manifest: dict[str, Any] | None, cfg: TargetConfig
) -> None:
    """Reject reusing a manifest created for a different environment, Gateway, or Auth issuer."""
    if not manifest:
        return
    prev_binding = manifest.get("targetBinding")
    if not isinstance(prev_binding, dict):
        raise RuntimeError(
            "Refused: Existing manifest is missing 'targetBinding' metadata. "
            "Cannot verify it belongs to the current environment/runtime."
        )
    expected = cfg.binding()
    mismatches = [
        f"{k}: manifest={prev_binding.get(k)!r} != current={expected[k]!r}"
        for k in (
            "environment",
            "gatewayUrl",
            "authMode",
            "authIssuer",
            "runtimeIdentity",
            *(("supabaseProjectRef",) if "supabaseProjectRef" in expected else ()),
        )
        if prev_binding.get(k) != expected[k]
    ]
    if mismatches:
        raise RuntimeError(
            f"Refused: Manifest target mismatch ({'; '.join(mismatches)})."
        )


def _first_non_empty(env: dict[str, str], *keys: str) -> str | None:
    for key in keys:
        val = (env.get(key) or "").strip()
        if val:
            return val
    return None


def is_modern_supabase_key(api_key: str | None) -> bool:
    """Return True for Supabase modern non-JWT API keys (sb_publishable_* / sb_secret_*)."""
    cleaned = (api_key or "").strip()
    return cleaned.startswith(("sb_publishable_", "sb_secret_"))


def build_supabase_headers(
    api_key: str, *, bearer: str | None = None
) -> dict[str, str]:
    """Build Supabase Auth HTTP headers.

    Modern sb_publishable_ / sb_secret_ keys are sent via apikey only (never Authorization Bearer).
    Genuine JWTs and legacy service_role JWTs are preserved in Authorization Bearer.
    """
    headers = {"apikey": api_key, "Content-Type": "application/json"}
    if bearer and not is_modern_supabase_key(bearer):
        headers["Authorization"] = f"Bearer {bearer}"
    return headers


def build_target_config_from_env(env_map: dict[str, str] | None = None) -> TargetConfig:
    env = env_map if env_map is not None else dict(os.environ)
    target_env = (
        (env.get("SEED_TARGET_ENV") or env.get("DEMO_TARGET_ENV") or "DEV")
        .strip()
        .upper()
    )
    if target_env == "TEST":
        gw = (
            env.get("SEED_GATEWAY_URL")
            or env.get("E2E_GATEWAY_URL")
            or "http://127.0.0.1:18080"
        )
        jwks = (
            env.get("SEED_JWKS_URL")
            or env.get("E2E_JWKS_URL")
            or "http://127.0.0.1:18090"
        )
        issuer = env.get("SEED_AUTH_ISSUER") or f"{jwks.rstrip('/')}/auth/v1"
        runtime_id = env.get("SEED_RUNTIME_IDENTITY") or "homecare-e2e"
        return TargetConfig(
            target_env="TEST",
            gateway_url=gw.rstrip("/"),
            auth_mode="local-jwks",
            auth_issuer=issuer.rstrip("/"),
            runtime_identity=runtime_id,
            jwks_url=jwks.rstrip("/"),
        )
    gw = (
        env.get("SEED_GATEWAY_URL")
        or env.get("DEMO_GATEWAY_URL")
        or "http://127.0.0.1:8080"
    )
    sb_url = (
        _first_non_empty(env, "DEV_SUPABASE_URL", "SUPABASE_URL") or ""
    ).rstrip("/")
    approved_ref = _first_non_empty(env, "DEV_APPROVED_SUPABASE_PROJECT_REF")
    issuer = (
        _first_non_empty(env, "SEED_AUTH_ISSUER", "SUPABASE_JWT_ISSUER")
        or (f"{sb_url}/auth/v1" if sb_url else "")
    ).rstrip("/")
    runtime_id = env.get("SEED_RUNTIME_IDENTITY") or "homecare-dev"
    publishable_key = _first_non_empty(
        env,
        "DEV_SUPABASE_PUBLISHABLE_KEY",
        "DEV_SUPABASE_ANON_KEY",
        "SUPABASE_PUBLISHABLE_KEY",
    )
    secret_key = _first_non_empty(
        env,
        "DEV_SUPABASE_SECRET_KEY",
        "DEV_SUPABASE_SERVICE_ROLE_KEY",
        "SUPABASE_SECRET_KEY",
    )
    return TargetConfig(
        target_env=target_env,
        gateway_url=gw.rstrip("/"),
        auth_mode="supabase-dev",
        auth_issuer=issuer,
        runtime_identity=runtime_id,
        jwks_url=(env.get("SEED_JWKS_URL") or env.get("DEMO_JWKS_URL") or None),
        supabase_url=sb_url or None,
        approved_supabase_project_ref=approved_ref,
        supabase_publishable_key=publishable_key,
        supabase_secret_key=secret_key,
        supabase_anon_key=publishable_key,
        supabase_service_role_key=secret_key,
        dev_user_password=env.get("DEV_DEMO_USER_PASSWORD"),
    )


class SeedClient(E2EClient):
    """Gateway client supporting BOTH real DEV Supabase Auth and isolated TEST local JWKS."""

    def __init__(self, cfg: TargetConfig) -> None:
        super().__init__(cfg.gateway_url, cfg.jwks_url or "")
        self.cfg = cfg
        self._sb_users_by_email: dict[str, dict[str, Any]] | None = None
        self._subs: dict[str, str] = {}
        self.request_count = 0

    def request(self, *args: Any, **kwargs: Any) -> dict[str, Any]:
        self.request_count += 1
        return super().request(*args, **kwargs)

    def _sb_request(
        self,
        method: str,
        path: str,
        *,
        api_key: str,
        bearer: str | None = None,
        body: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        assert self.cfg.supabase_url
        url = f"{self.cfg.supabase_url.rstrip('/')}{path}"
        headers = build_supabase_headers(api_key, bearer=bearer)
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        for attempt in range(5):
            try:
                with urllib.request.urlopen(req, timeout=15) as resp:
                    raw = resp.read().decode("utf-8")
                    return json.loads(raw) if raw else {}
            except urllib.error.HTTPError as exc:
                err_body = exc.read().decode("utf-8", errors="replace")
                if exc.code == 429 and attempt < 4:
                    retry_after = exc.headers.get("Retry-After") if exc.headers else None
                    try:
                        delay = max(1.0, float(retry_after)) if retry_after else (1.5 * (2**attempt))
                    except ValueError:
                        delay = 1.5 * (2**attempt)
                    emit_progress(
                        "supabase.rate_limit",
                        f"Supabase 429 on {path}; retrying in {delay:.1f}s ({attempt + 1}/4)",
                    )
                    time.sleep(delay)
                    continue
                raise GatewayHttpError(exc.code, path, err_body) from exc
        raise RuntimeError("unreachable")

    def _load_supabase_users(self) -> dict[str, dict[str, Any]]:
        if self._sb_users_by_email is not None:
            return self._sb_users_by_email
        secret_key = self.cfg.effective_secret_key
        assert secret_key
        users: dict[str, dict[str, Any]] = {}
        page = 1
        while True:
            resp = self._sb_request(
                "GET",
                f"/auth/v1/admin/users?page={page}&per_page=1000",
                api_key=secret_key,
                bearer=secret_key,
            )
            batch = resp.get("users", [])
            for u in batch:
                email = (u.get("email") or "").lower()
                if email:
                    users[email] = u
            if len(batch) < 1000:
                break
            page += 1
        self._sb_users_by_email = users
        return users

    def _provision_and_login_supabase_dev(
        self, identity: dict[str, Any]
    ) -> tuple[str, str]:
        key = identity["key"]
        if key in self._tokens and key in self._subs:
            return self._subs[key], self._tokens[key]
        secret_key = self.cfg.effective_secret_key
        publishable_key = self.cfg.effective_publishable_key
        assert secret_key and publishable_key and self.cfg.dev_user_password
        email = identity["email"].lower()
        role = identity["role"]
        roles = [role] + (["PROVIDER"] if role == "ORGANIZATION" else [])
        existing_users = self._load_supabase_users()
        user = existing_users.get(email)
        if user is None:
            user = self._sb_request(
                "POST",
                "/auth/v1/admin/users",
                api_key=secret_key,
                bearer=secret_key,
                body={
                    "email": email,
                    "password": self.cfg.dev_user_password,
                    "email_confirm": True,
                    "app_metadata": {"roles": roles},
                    "user_metadata": {
                        "full_name": identity.get("fullName", f"Demo {key}")
                    },
                },
            )
            existing_users[email] = user
        sub = str(user["id"])
        token_resp = self._sb_request(
            "POST",
            "/auth/v1/token?grant_type=password",
            api_key=publishable_key,
            body={"email": email, "password": self.cfg.dev_user_password},
        )
        time.sleep(0.15)
        token = str(token_resp["access_token"])
        self._subs[key] = sub
        self._tokens[key] = token
        return sub, token

    def mint_token(self, identity: dict[str, Any]) -> tuple[str, str]:
        if self.cfg.auth_mode == "supabase-dev":
            return self._provision_and_login_supabase_dev(identity)
        key = identity["key"]
        sub = str(uuid.uuid5(DEMO_NAMESPACE, f"homecare-demo:{key}"))
        if key in self._tokens:
            return sub, self._tokens[key]
        role = identity["role"]
        roles = [role]
        if role == "ORGANIZATION":
            roles.append("PROVIDER")
        payload = {
            "sub": sub,
            "email": identity["email"],
            "roles": roles,
            "user_status": identity.get("status", "ACTIVE"),
            "full_name": identity.get("fullName", f"Demo {key}"),
        }
        req = urllib.request.Request(
            f"{self.jwks_url}/e2e/token",
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        token = data["access_token"]
        self._subs[key] = sub
        self._tokens[key] = token
        return sub, token

    def upload_public_image(
        self, token: str, org_id: str, png_path: Path, *, purpose: str = "PUBLIC_IMAGE"
    ) -> str:
        png_bytes = png_path.read_bytes()
        init_up = self.request(
            "POST",
            "/api/v1/media/uploads/init",
            token,
            org_id=org_id,
            body={
                "purpose": purpose,
                "fileName": png_path.name,
                "contentType": "image/png",
                "expectedSizeBytes": len(png_bytes),
                "organizationId": org_id,
            },
        )["data"]
        media_id = init_up["mediaId"]
        upload_url = init_up["uploadUrl"]
        if upload_url.startswith("/"):
            upload_url = f"{self.gateway_url}{upload_url}"
        put_req = urllib.request.Request(
            upload_url,
            data=png_bytes,
            headers={"Content-Type": "image/png", "Authorization": f"Bearer {token}"},
            method="PUT",
        )
        with urllib.request.urlopen(put_req, timeout=15) as resp:
            if not (200 <= resp.status < 300):
                raise RuntimeError(f"Media PUT failed: HTTP {resp.status}")
        self.request(
            "POST",
            f"/api/v1/media/uploads/{media_id}/confirm",
            token,
            org_id=org_id,
            body={},
        )
        return str(media_id)


def provision_demo(
    biz_seed_path: Path,
    media_dir: Path,
    cfg: TargetConfig,
    existing_manifest: dict[str, Any] | None = None,
    *,
    client: SeedClient | None = None,
    checkpoint_cb: Callable[[dict[str, Any]], None] | None = None,
    catalog_snapshot_path: Path | None = None,
) -> dict[str, Any]:
    started_at = time.monotonic()
    validate_manifest_binding(existing_manifest, cfg)
    biz = json.loads(biz_seed_path.read_text(encoding="utf-8"))
    resolved_catalog_path = (
        catalog_snapshot_path
        if catalog_snapshot_path is not None
        else biz_seed_path.parent.parent / "catalog" / "catalog-snapshot.json"
    )
    if resolved_catalog_path.is_file():
        snapshot = json.loads(resolved_catalog_path.read_text(encoding="utf-8"))
        if snapshot.get("serviceTemplates"):
            errors = validate_catalog_snapshot(snapshot)
            errors.extend(validate_business_seed(biz, snapshot, set(), set()))
            if errors:
                raise ValueError("Invalid demo fixtures: " + "; ".join(errors))
    verified_catalog_images, verified_part_images, catalog_models = load_verified_catalog_bundle(
        resolved_catalog_path
    )
    verified_service_images = load_verified_service_image_urls(resolved_catalog_path)
    client = client or SeedClient(cfg)
    prev_media = dict((existing_manifest or {}).get("uploadedMedia", {}))
    prev_products = dict((existing_manifest or {}).get("products", {}))

    # 1. Mint deterministic identities
    identities: dict[str, dict[str, Any]] = {}
    tokens: dict[str, str] = {}
    for ident in biz["identities"]:
        sub, tok = client.mint_token(ident)
        identities[ident["key"]] = {**ident, "sub": sub}
        tokens[ident["key"]] = tok
    admin_tok = tokens["demoAdmin"]

    # 2. Provision expanded Service Categories (idempotent by code)
    existing_cats = {
        c["code"]: c
        for c in _items(client.request("GET", "/api/v1/service-categories", admin_tok))
    }
    service_categories: dict[str, str] = {}
    for idx, cat in enumerate(biz["serviceCategories"]):
        code = cat["code"]
        direct_cat_url = verified_service_images.get(code)
        if code in existing_cats:
            existing_cat = existing_cats[code]
            if (
                direct_cat_url
                and not existing_cat.get("thumbnailMediaId")
                and existing_cat.get("thumbnailUrl") != direct_cat_url
            ):
                client.request(
                    "PATCH",
                    f"/api/v1/admin/service-categories/{existing_cat['id']}",
                    admin_tok,
                    body={"thumbnailUrl": direct_cat_url},
                )
            service_categories[code] = existing_cat["id"]
            continue
        cat_body: dict[str, Any] = {
            "code": code,
            "name": cat["name"],
            "description": f"Danh mục dịch vụ {cat['name']} (HomeCare Demo)",
            "iconName": cat.get("iconKey") or cat.get("iconName") or "wrench",
            "displayOrder": 10 + idx,
            "active": True,
            "requiresQualification": bool(cat.get("requiresQualification", False)),
            "riskLevel": cat.get("riskLevel", "LOW"),
            "minWorkmanshipDays": 0,
            "maxWorkmanshipDays": 90,
            "defaultWorkmanshipDays": cat.get("defaultWorkmanshipDays", 14),
        }
        if direct_cat_url:
            cat_body["thumbnailUrl"] = direct_cat_url
        created = client.request(
            "POST",
            "/api/v1/admin/service-categories",
            admin_tok,
            body=cat_body,
        )["data"]
        service_categories[code] = created["id"]

    # 3. Provision 9 Organizations + Admin approval
    orgs: dict[str, dict[str, Any]] = {}
    for org_cfg in biz["organizations"]:
        ok = org_cfg["key"]
        owner_tok = tokens[f"owner_{ok}"]
        existing_orgs = _items(
            client.request("GET", "/api/v1/organizations/my", owner_tok)
        )
        matched = next(
            (
                o
                for o in existing_orgs
                if (o.get("organizationName") or o.get("name")) == org_cfg["name"]
            ),
            None,
        )
        if matched is None:
            matched = client.request(
                "POST",
                "/api/v1/organizations",
                owner_tok,
                body={
                    "name": org_cfg["name"],
                    "type": org_cfg["type"],
                    "legalEntityType": org_cfg["legalEntityType"],
                    "taxCode": org_cfg["taxCode"],
                    "phone": org_cfg["phone"],
                    "city": org_cfg["city"],
                    "address": f"Văn phòng {org_cfg['name']}, {org_cfg['city']}",
                    "description": f"Đơn vị dịch vụ & vật tư giả lập HomeCare ({org_cfg['specialty']}).",
                    "identityEvidenceRefs": f"demo/evidence/{ok}-license.pdf",
                },
            )["data"]
        org_id = matched.get("organizationId") or matched["id"]
        org_status = matched.get("organizationStatus") or matched.get("status")
        if org_status not in ("APPROVED", "ACTIVE"):
            matched = client.request(
                "POST",
                f"/api/v1/admin/organizations/{org_id}/approve",
                admin_tok,
                body={"note": "DEMO dataset approval"},
            )["data"]
            org_status = matched.get("organizationStatus") or matched.get("status")
        orgs[ok] = {
            "id": org_id,
            "name": matched.get("organizationName") or matched.get("name"),
            "status": org_status,
            "type": matched["type"],
            "provinceCode": org_cfg["provinceCode"],
            "wardCode": org_cfg["wardCode"],
        }

    # 3b. Submit & verify required organization qualification credentials (idempotent)
    cred_types = [
        ct
        for ct in _items(
            client.request("GET", "/api/v1/admin/credential-types?active=true", admin_tok)
        )
        if ct.get("defaultTargetScope", "ORGANIZATION") == "ORGANIZATION"
    ]
    if cred_types:
        for ok, org in orgs.items():
            if org["type"] == "COMMERCE":
                continue
            owner_tok = tokens[f"owner_{ok}"]
            existing_creds = {
                str(c.get("credentialTypeId")): c
                for c in _items(
                    client.request(
                        "GET",
                        "/api/v1/providers/current/credentials",
                        owner_tok,
                        org_id=org["id"],
                    )
                )
                if c.get("credentialTypeId")
            }
            for ct in cred_types:
                ct_id = str(ct["id"])
                cur_cred = existing_creds.get(ct_id)
                if (
                    cur_cred
                    and cur_cred.get("status") == "VERIFIED"
                    and cur_cred.get("documents")
                ):
                    continue
                if not cur_cred or not cur_cred.get("documents"):
                    doc_png = media_dir / "demo-other.png"
                    if not doc_png.exists() and media_dir.exists():
                        doc_png = next(media_dir.glob("*.png"), None)
                    if doc_png is not None and doc_png.exists():
                        doc_media_id = client.upload_public_image(
                            owner_tok, org["id"], doc_png, purpose="PRIVATE_DOCUMENT"
                        )
                    else:
                        with tempfile.TemporaryDirectory() as tmp_doc_dir:
                            tmp_png = Path(tmp_doc_dir) / f"{ct['code']}.png"
                            tmp_png.write_bytes(
                                base64.b64decode(
                                    "iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAYAAAAf8/9hAAAAG0lEQVR4nGPQztnwnxLMMGrAqAGjBvwfJgYAABlDRh85zjoJAAAAAElFTkSuQmCC"
                                )
                            )
                            doc_media_id = client.upload_public_image(
                                owner_tok, org["id"], tmp_png, purpose="PRIVATE_DOCUMENT"
                            )
                    doc_entry: dict[str, Any] = {
                        "fileName": f"{ct['code']}.png",
                        "contentType": "image/png",
                    }
                    if doc_media_id:
                        doc_entry["mediaId"] = doc_media_id
                    else:
                        doc_entry["objectKey"] = f"demo/credentials/{ok}/{ct['code']}.png"
                    cur_cred = client.request(
                        "POST",
                        f"/api/v1/providers/current/credentials/{ct_id}",
                        owner_tok,
                        org_id=org["id"],
                        body={
                            "expiresAt": "2028-12-31T00:00:00Z",
                            "certificateNumber": f"HC-DEMO-{ok}-{ct['code']}",
                            "issuedBy": "Sở Công Thương",
                            "issuedAt": "2025-01-01T00:00:00Z",
                            "documents": [doc_entry],
                        },
                    )["data"]
                if cur_cred.get("status") != "VERIFIED":
                    client.request(
                        "POST",
                        f"/api/v1/admin/credentials/{cur_cred['id']}/verify",
                        admin_tok,
                        body={
                            "decision": "VERIFIED",
                            "reason": "DEMO dataset qualification verification",
                        },
                    )

    # 4. Provision Memberships (ORG_ADMIN, ORG_STAFF, ORG_TECHNICIAN)
    members_cache: dict[str, set[str]] = {}
    for ok, org in orgs.items():
        cur = _items(
            client.request(
                "GET",
                "/api/v1/organizations/current/members?page=1&size=100",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            )
        )
        members_cache[ok] = {m["userId"] for m in cur if m.get("userId")}

    for ident in biz["identities"]:
        ok = ident.get("orgKey")
        role = ident.get("orgRole")
        if not ok or role == "ORG_OWNER":
            continue
        sub = identities[ident["key"]]["sub"]
        if sub in members_cache[ok]:
            continue
        try:
            client.request(
                "POST",
                "/api/v1/organizations/current/members",
                tokens[f"owner_{ok}"],
                org_id=orgs[ok]["id"],
                body={"userId": sub, "role": role},
            )
            members_cache[ok].add(sub)
        except GatewayHttpError as exc:
            if not (exc.status == 409 and "MEMBER_ALREADY_EXISTS" in exc.body):
                raise

    # 5. Provision Technicians + Real Weekly Schedules (08:00-12:00 & 13:00-18:00 Mon-Sun)
    technicians: dict[str, dict[str, Any]] = {}
    days_of_week = [
        "MONDAY",
        "TUESDAY",
        "WEDNESDAY",
        "THURSDAY",
        "FRIDAY",
        "SATURDAY",
        "SUNDAY",
    ]
    weekly_intervals = []
    for dow in days_of_week:
        weekly_intervals.append(
            {"dayOfWeek": dow, "startTime": "08:00:00", "endTime": "12:00:00"}
        )
        weekly_intervals.append(
            {"dayOfWeek": dow, "startTime": "13:00:00", "endTime": "18:00:00"}
        )
    schedule_payload = {
        "timezone": "Asia/Ho_Chi_Minh",
        "effectiveFrom": date.today().isoformat(),
        "intervals": weekly_intervals,
    }
    tech_by_org: dict[str, list[dict[str, Any]]] = {}
    for ok, org in orgs.items():
        if org["type"] == "COMMERCE":
            continue
        tech_by_org[ok] = _items(
            client.request(
                "GET",
                f"/api/v1/technicians?providerId={org['id']}&includeInactive=true&page=1&size=100",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            )
        )

    for ident in biz["identities"]:
        if ident["role"] != "TECHNICIAN":
            continue
        ok = ident["orgKey"]
        org = orgs[ok]
        if org["type"] == "COMMERCE":
            continue
        sub = identities[ident["key"]]["sub"]
        matched = next(
            (
                t
                for t in tech_by_org[ok]
                if t.get("profileId") == sub or t.get("fullName") == ident["fullName"]
            ),
            None,
        )
        if matched is None:
            matched = client.request(
                "POST",
                "/api/v1/technicians",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
                body={
                    "providerId": org["id"],
                    "profileId": sub,
                    "fullName": ident["fullName"],
                    "specialties": ident.get("skills", ["AC_CLEANING_MAINTENANCE"]),
                    "experienceYears": 4,
                    "status": "ACTIVE",
                    "serviceAreaCodes": [org["provinceCode"], org["wardCode"]],
                },
            )["data"]
            tech_by_org[ok].append(matched)
        # Ensure technician has a real active weekly schedule (idempotent check)
        sched_overview = (
            client.request(
                "GET",
                f"/api/v1/technicians/{matched['id']}/weekly-schedules",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            ).get("data")
            or {}
        )
        if not sched_overview.get("currentRule"):
            client.request(
                "PUT",
                f"/api/v1/technicians/{matched['id']}/weekly-schedules",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
                body=schedule_payload,
            )
        technicians[ident["key"]] = {
            "id": matched["id"],
            "profileId": sub,
            "organizationId": org["id"],
        }

    # 6. Upload & finalize clean local category PNGs via Media Service (1:1 per newly created offering/product)
    uploaded_media: dict[str, str] = dict(prev_media)

    def upload_media_for_entity(
        entity_key: str, org_key: str, category: str, *, force_fresh: bool = False
    ) -> str | None:
        if not force_fresh and entity_key in uploaded_media:
            return uploaded_media[entity_key]
        png = media_dir / f"demo-{category.lower()}.png"
        if not png.exists():
            png = media_dir / "demo-other.png"
        if not png.exists():
            return None
        mid = client.upload_public_image(
            tokens[f"owner_{org_key}"], orgs[org_key]["id"], png
        )
        uploaded_media[entity_key] = mid
        return mid

    def _create_with_stale_media_recovery(
        entity_key: str,
        org_key: str,
        category: str,
        create_fn: Callable[[str | None], dict[str, Any]],
    ) -> dict[str, Any]:
        had_cached = entity_key in uploaded_media
        media_id = upload_media_for_entity(entity_key, org_key, category)
        try:
            return create_fn(media_id)
        except GatewayHttpError as exc:
            if had_cached and exc.status in (404, 409):
                # Stale media ID from an earlier interrupted run -> re-upload fresh asset once
                fresh_id = upload_media_for_entity(
                    entity_key, org_key, category, force_fresh=True
                )
                return create_fn(fresh_id)
            raise

    # 7. Provision Service Offerings + Coverage + Publish
    offerings: dict[str, dict[str, Any]] = {}
    off_cache: dict[str, dict[str, dict[str, Any]]] = {}
    for ok, org in orgs.items():
        if org["type"] == "COMMERCE":
            continue
        cur = _items(
            client.request(
                "GET",
                f"/api/v1/services?providerId={org['id']}&includeInactive=true&page=1&size=100",
                tokens[f"owner_{ok}"],
                org_id=org["id"],
            )
        )
        off_cache[ok] = {o["name"]: o for o in cur}

    for off_cfg in biz["serviceOfferings"]:
        ok = off_cfg["orgKey"]
        org = orgs[ok]
        owner_tok = tokens[f"owner_{ok}"]
        existing = off_cache[ok].get(off_cfg["name"])
        direct_svc_url = (verified_part_images.get(off_cfg.get("partImageRef"))
                          or off_cfg.get("imageUrl") or verified_service_images.get(off_cfg["category"]))
        scope = demo_service_scope(off_cfg)
        if existing is None:
            base_service_body: dict[str, Any] = {
                "providerId": org["id"],
                "name": off_cfg["name"],
                "category": off_cfg["category"],
                "description": f"Dịch vụ {off_cfg['name']} do {org['name']} thực hiện theo quy chuẩn HomeCare.",
                "shortDescription": off_cfg["name"],
                **scope,
                "basePrice": off_cfg["basePrice"],
                "estimatedDurationMinutes": off_cfg["durationMinutes"],
                "active": False,
                "priceType": off_cfg["priceType"],
                "inspectionFee": off_cfg["inspectionFee"],
                "inspectionFeePolicy": off_cfg.get("inspectionFeePolicy", "NO_FEE"),
                "workmanshipDurationDays": 14,
            }
            if direct_svc_url:
                created = client.request(
                    "POST",
                    "/api/v1/services",
                    owner_tok,
                    org_id=org["id"],
                    body={**base_service_body, "thumbnailUrl": direct_svc_url},
                )["data"]
            else:
                created = _create_with_stale_media_recovery(
                    f"off:{off_cfg['key']}",
                    ok,
                    "AC" if "AC" in off_cfg["category"] else "OTHER",
                    lambda thumb_id: client.request(
                        "POST",
                        "/api/v1/services",
                        owner_tok,
                        org_id=org["id"],
                        body={**base_service_body, "thumbnailMediaId": thumb_id},
                    )["data"],
                )
            existing = created
            off_cache[ok][existing["name"]] = existing
        else:
            patch = {k: v for k, v in scope.items() if not existing.get(k)}
            if (direct_svc_url and not existing.get("thumbnailMediaId")
                    and existing.get("thumbnailUrl") != direct_svc_url):
                patch["thumbnailUrl"] = direct_svc_url
            if patch:
                existing = client.request(
                    "PATCH", f"/api/v1/services/{existing['id']}", owner_tok,
                    org_id=org["id"], body=patch,
                )["data"]
                off_cache[ok][existing["name"]] = existing
        # Crash-safe recovery: always ensure coverage, publish, and active on unpublished/inactive offerings
        if existing.get("publicationStatus") != "PUBLISHED":
            client.request(
                "PUT",
                f"/api/v1/services/{existing['id']}/coverage",
                owner_tok,
                org_id=org["id"],
                body={
                    "areas": [
                        {
                            "locationCode": org["provinceCode"],
                            "level": "PROVINCE",
                            "active": True,
                        },
                        {
                            "locationCode": org["wardCode"],
                            "level": "WARD",
                            "active": True,
                        },
                    ]
                },
            )
            existing = client.request(
                "POST",
                f"/api/v1/services/{existing['id']}/publish",
                owner_tok,
                org_id=org["id"],
            )["data"]
            off_cache[ok][existing["name"]] = existing
        if not existing.get("active"):
            existing = client.request(
                "PATCH",
                f"/api/v1/services/{existing['id']}",
                owner_tok,
                org_id=org["id"],
                body={"active": True},
            )["data"]
            off_cache[ok][existing["name"]] = existing
        offerings[off_cfg["key"]] = {
            "id": existing["id"],
            "orgKey": ok,
            "providerId": org["id"],
            "category": existing["category"],
            "priceType": existing.get("priceType"),
            "publicationStatus": existing.get("publicationStatus"),
            "active": bool(existing.get("active")),
        }

    # 8. Provision 160 Products (CRITICAL: ONLY set initialStock when newly created!)
    products: dict[str, dict[str, Any]] = {}
    prod_cache: dict[str, dict[str, dict[str, Any]]] = {}
    for ok, org in orgs.items():
        if org["type"] == "SERVICE":
            continue
        prod_cache[ok] = {}
        page = 1
        while True:
            cur = _items(
                client.request(
                    "GET",
                    f"/api/v1/products?merchantId={org['id']}&includeInactive=true&page={page}&size=100",
                    tokens[f"owner_{ok}"],
                    org_id=org["id"],
                )
            )
            for p in cur:
                prod_cache[ok][p["sku"]] = p
            if len(cur) < 100:
                break
            page += 1

    newly_created_products = 0
    recovered_inventory_products = 0
    direct_url_products = 0
    fallback_products = 0
    preserved_media_products = 0
    updated_direct_url_products = 0
    storage_uploads_avoided = 0
    allow_explicit_inv_recovery = (
        os.environ.get("SEED_ALLOW_EXPLICIT_INVENTORY_RECOVERY", "").lower() == "true"
    )

    def _emit_checkpoint() -> None:
        if checkpoint_cb is None:
            return
        checkpoint_cb(
            {
                "datasetVersion": biz["datasetVersion"],
                "dataset": biz["dataset"],
                "provisionedAtUtc": datetime.now(timezone.utc).isoformat(),
                "targetBinding": cfg.binding(),
                "gatewayUrl": cfg.gateway_url,
                "identities": identities,
                "serviceCategories": service_categories,
                "organizations": orgs,
                "technicians": technicians,
                "serviceOfferings": offerings,
                "products": products,
                "households": {},
                "devices": {},
                "uploadedMedia": uploaded_media,
            }
        )

    for prod_cfg in biz["products"]:
        ok = prod_cfg["orgKey"]
        org = orgs[ok]
        owner_tok = tokens[f"owner_{ok}"]
        existing = prod_cache[ok].get(prod_cfg["sku"])
        prev_prod_meta = prev_products.get(prod_cfg["key"], {})
        prev_inv_state = prev_prod_meta.get("inventoryState")
        mk = str(prod_cfg.get("catalogModelKey") or "").strip()
        img_ref = str(prod_cfg.get("imageRef") or "").strip()
        direct_image_url = verified_catalog_images.get(mk) or verified_part_images.get(img_ref)
        if existing is None:
            cat_model = catalog_models.get(mk, {})
            specs = cat_model.get("specs") or {}
            spec_parts = [f"{k}: {v}" for k, v in list(specs.items())[:4]]
            spec_suffix = f" Thông số: {', '.join(spec_parts)}." if spec_parts else ""
            warr_months = cat_model.get("manufacturerWarrantyMonths")
            warr_suffix = f" Bảo hành hãng {warr_months} tháng." if isinstance(warr_months, int) and warr_months > 0 else ""
            enriched_desc = (
                f"{prod_cfg['name']} — mã {prod_cfg['model']}, cung cấp bởi {org['name']}.{spec_suffix}{warr_suffix}"
            )[:1490]
            # Direct external URL or native UI fallback — omit imageMediaId to avoid Storage uploads
            product_body: dict[str, Any] = {
                "merchantId": org["id"],
                "sku": prod_cfg["sku"],
                "name": prod_cfg["name"],
                "category": prod_cfg["category"],
                "brand": prod_cfg["brand"],
                "model": prod_cfg["model"],
                "productType": prod_cfg["productType"],
                "warrantyMonths": prod_cfg["warrantyMonths"],
                "returnWindowDays": prod_cfg["returnWindowDays"],
                "description": enriched_desc,
                "unitPrice": prod_cfg["unitPrice"],
                "status": "ACTIVE",
                "deviceEligibility": prod_cfg["deviceEligibility"],
                "warrantyStartTrigger": prod_cfg["warrantyStartTrigger"],
                "installable": prod_cfg["installable"],
            }
            if prod_cfg.get("defaultInstallCategory"):
                product_body["defaultInstallCategory"] = prod_cfg["defaultInstallCategory"]
            if direct_image_url:
                product_body["imageUrl"] = direct_image_url
                direct_url_products += 1
            else:
                fallback_products += 1
            storage_uploads_avoided += 1
            created = client.request(
                "POST",
                "/api/v1/products",
                owner_tok,
                org_id=org["id"],
                body=product_body,
            )["data"]
            # Checkpoint PENDING_INIT immediately after POST /products before PATCH /inventory
            products[prod_cfg["key"]] = {
                "id": created["id"],
                "sku": created["sku"],
                "orgKey": ok,
                "merchantId": org["id"],
                "unitPrice": created["unitPrice"],
                "availableQty": created.get("availableQty", 0),
                "installable": created["installable"],
                "inventoryState": "PENDING_INIT",
            }
            _emit_checkpoint()
            created = client.request(
                "PATCH",
                f"/api/v1/products/{created['id']}/inventory",
                owner_tok,
                org_id=org["id"],
                body={"availableQty": prod_cfg["initialStock"]},
            )["data"]
            existing = created
            prod_cache[ok][existing["sku"]] = existing
            newly_created_products += 1
            inv_state = "INITIALIZED"
        else:
            # Safe handling of already-provisioned products:
            # Never overwrite imageUrl if imageMediaId is attached (avoids inconsistent media ownership)
            if existing.get("imageMediaId"):
                preserved_media_products += 1
            elif direct_image_url:
                if existing.get("imageUrl") != direct_image_url:
                    existing = client.request(
                        "PATCH",
                        f"/api/v1/products/{existing['id']}",
                        owner_tok,
                        org_id=org["id"],
                        body={"imageUrl": direct_image_url},
                    )["data"]
                    prod_cache[ok][existing["sku"]] = existing
                    updated_direct_url_products += 1
                direct_url_products += 1
            else:
                fallback_products += 1

            if (
                prev_inv_state == "PENDING_INIT"
                and allow_explicit_inv_recovery
                and existing.get("availableQty", 0) == 0
                and existing.get("reservedQty", 0) == 0
                and prod_cfg["initialStock"] > 0
            ):
                # Authoritative recovery ONLY when manifest proves PENDING_INIT + explicit operator opt-in
                existing = client.request(
                    "PATCH",
                    f"/api/v1/products/{existing['id']}/inventory",
                    owner_tok,
                    org_id=org["id"],
                    body={"availableQty": prod_cfg["initialStock"]},
                )["data"]
                prod_cache[ok][existing["sku"]] = existing
                recovered_inventory_products += 1
                inv_state = "INITIALIZED"
            else:
                # Never replenish an existing product without authoritative PENDING_INIT + explicit opt-in
                # (protects sold-out products with 0 available/reserved even if manifest is missing)
                inv_state = prev_inv_state or "EXISTING_UNTOUCHED"
        products[prod_cfg["key"]] = {
            "id": existing["id"],
            "sku": existing["sku"],
            "orgKey": ok,
            "merchantId": org["id"],
            "unitPrice": existing["unitPrice"],
            "availableQty": existing["availableQty"],
            "installable": existing["installable"],
            "defaultInstallCategory": existing.get("defaultInstallCategory"),
            "inventoryState": inv_state,
            "inventoryInitialized": inv_state == "INITIALIZED",
        }

    # Link only the fixture's exact template at the same merchant.
    installation_ids = {
        (o["orgKey"], o["serviceRef"]): offerings[o["key"]]["id"]
        for o in biz["serviceOfferings"] if o.get("serviceRef")
    }
    for item in biz["products"]:
        if item.get("installationServiceRef"):
            products[item["key"]]["expectedInstallCategory"] = item["defaultInstallCategory"]
            products[item["key"]]["installationOfferingId"] = installation_ids[
                (item["orgKey"], item["installationServiceRef"])
            ]

    # 9. Provision 24 Households + 72 Appliances + Warranties + Maintenance Schedules + Care History
    households: dict[str, dict[str, Any]] = {}
    devices: dict[str, dict[str, Any]] = {}
    today = date.today()
    for hh_cfg in biz["households"]:
        cust_key = hh_cfg["ownerKey"]
        cust_tok = tokens[cust_key]
        existing_hhs = _items(
            client.request("GET", "/api/v1/households?page=1&size=50", cust_tok)
        )
        hh = next((h for h in existing_hhs if h.get("name") == hh_cfg["name"]), None)
        if hh is None:
            hh = client.request(
                "POST",
                "/api/v1/households",
                cust_tok,
                body={
                    "name": hh_cfg["name"],
                    "address": hh_cfg["address"]["line"],
                    "timezone": "Asia/Ho_Chi_Minh",
                },
            )["data"]
        households[hh_cfg["key"]] = {
            "id": hh["id"],
            "ownerKey": cust_key,
            "name": hh["name"],
        }

        existing_devs = {
            d.get("serialNumber"): d
            for d in _items(
                client.request("GET", "/api/v1/devices?page=1&size=50", cust_tok)
            )
        }
        for dev_cfg in hh_cfg["devices"]:
            dev = existing_devs.get(dev_cfg["serial"])
            if dev is None:
                dev = client.request(
                    "POST",
                    "/api/v1/devices",
                    cust_tok,
                    body={
                        "householdId": hh["id"],
                        "name": dev_cfg["name"],
                        "deviceType": dev_cfg["deviceType"],
                        "brand": dev_cfg["brand"],
                        "model": dev_cfg["model"],
                        "serialNumber": dev_cfg["serial"],
                        "purchaseDate": (today - timedelta(days=120)).isoformat(),
                    },
                )["data"]
            dev_id = dev["id"]
            # Crash-safe child recovery: query persisted child records and create only missing ones
            existing_warranties = _items(
                client.request(
                    "GET",
                    f"/api/v1/devices/{dev_id}/warranties?page=1&size=20",
                    cust_tok,
                )
            )
            if not existing_warranties:
                client.request(
                    "POST",
                    f"/api/v1/devices/{dev_id}/warranties",
                    cust_tok,
                    body={
                        "providerName": f"Bảo hành {dev_cfg['brand']} Việt Nam",
                        "startsOn": (today - timedelta(days=120)).isoformat(),
                        "endsOn": (today + timedelta(days=245)).isoformat(),
                        "notes": "Hồ sơ bảo hành thiết bị mẫu HomeCare Demo",
                    },
                )
            existing_schedules = _items(
                client.request(
                    "GET",
                    f"/api/v1/devices/{dev_id}/maintenance-schedules?page=1&size=20",
                    cust_tok,
                )
            )
            if not existing_schedules:
                client.request(
                    "POST",
                    f"/api/v1/devices/{dev_id}/maintenance-schedules",
                    cust_tok,
                    body={
                        "title": "Bảo dưỡng định kỳ 6 tháng",
                        "cadenceMonths": 6,
                        "dueOn": (today + timedelta(days=15)).isoformat(),
                        "reminderEnabled": True,
                    },
                )
            existing_care = _items(
                client.request(
                    "GET",
                    f"/api/v1/devices/{dev_id}/care-history?page=1&size=20",
                    cust_tok,
                )
            )
            if not existing_care:
                client.request(
                    "POST",
                    f"/api/v1/devices/{dev_id}/care-history",
                    cust_tok,
                    body={
                        "careType": "MAINTENANCE",
                        "title": "Kiểm tra & vệ sinh định kỳ ban đầu",
                    },
                )
            devices[dev_cfg["key"]] = {
                "id": dev["id"],
                "householdId": hh["id"],
                "ownerKey": cust_key,
                "deviceType": dev["deviceType"],
                "brand": dev["brand"],
                "model": dev["model"],
                "serialNumber": dev["serialNumber"],
            }

    unique_offering_ids = {str(o["id"]) for o in offerings.values() if o.get("id")}
    if len(unique_offering_ids) != len(offerings):
        raise RuntimeError(
            f"Seed verification failed: duplicate logical offerings collapsed "
            f"({len(offerings)} fixture keys -> {len(unique_offering_ids)} unique persisted IDs)."
        )
    published_offerings = sum(
        1
        for o in offerings.values()
        if o.get("publicationStatus") == "PUBLISHED" and o.get("active")
    )
    if published_offerings != len(offerings):
        raise RuntimeError(
            f"Seed verification failed: only {published_offerings}/{len(offerings)} service offerings are PUBLISHED+active."
        )

    unique_product_ids = {str(p["id"]) for p in products.values() if p.get("id")}
    unique_device_ids = {str(d["id"]) for d in devices.values() if d.get("id")}
    elapsed_seconds = round(time.monotonic() - started_at, 3)
    http_requests_total = int(getattr(client, "request_count", 0))
    image_coverage_pct = round(
        (direct_url_products / len(products) * 100.0) if products else 0.0, 2
    )
    persisted_counts = {
        "serviceCategories": len(service_categories),
        "organizations": len(orgs),
        "technicians": len(technicians),
        "serviceOfferings": len(offerings),
        "uniquePersistedOfferings": len(unique_offering_ids),
        "publishedActiveOfferings": published_offerings,
        "products": len(products),
        "uniquePersistedProducts": len(unique_product_ids),
        "newlyCreatedProductsThisRun": newly_created_products,
        "recoveredInventoryProductsThisRun": recovered_inventory_products,
        "productsWithDirectImageUrl": direct_url_products,
        "productsWithCategoryFallback": fallback_products,
        "productsPreservedAttachedMedia": preserved_media_products,
        "productsUpdatedDirectUrlThisRun": updated_direct_url_products,
        "productStorageUploadsAvoided": storage_uploads_avoided,
        "imageCoveragePct": image_coverage_pct,
        "httpRequestsTotal": http_requests_total,
        "elapsedSeconds": elapsed_seconds,
        "households": len(households),
        "devices": len(devices),
        "uniquePersistedDevices": len(unique_device_ids),
        "uploadedMediaAssets": len(uploaded_media),
    }
    emit_progress(
        "provision.complete",
        f"Provisioned {biz['datasetVersion']}",
        orgs=len(orgs),
        uniqueOfferings=len(unique_offering_ids),
        uniqueProducts=len(unique_product_ids),
        devices=len(unique_device_ids),
        imageCoveragePct=image_coverage_pct,
        httpRequests=http_requests_total,
        elapsedSeconds=elapsed_seconds,
    )

    manifest = {
        "datasetVersion": biz["datasetVersion"],
        "dataset": biz["dataset"],
        "provisionedAtUtc": datetime.now(timezone.utc).isoformat(),
        "targetBinding": cfg.binding(),
        "gatewayUrl": cfg.gateway_url,
        "identities": identities,
        "serviceCategories": service_categories,
        "organizations": orgs,
        "technicians": technicians,
        "serviceOfferings": offerings,
        "products": products,
        "households": households,
        "devices": devices,
        "uploadedMedia": uploaded_media,
        "persistedCounts": persisted_counts,
    }
    if checkpoint_cb is not None:
        checkpoint_cb(manifest)
    return manifest


def verify_live_dataset(
    cfg: TargetConfig,
    seed_manifest_path: Path,
    journey_manifest_path: Path | None = None,
    *,
    client: Any | None = None,
    env_map: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Verify actual persisted entities in the running Gateway against the resolved seed manifest."""
    validate_target_config(cfg, env_map=env_map)
    if not seed_manifest_path.exists():
        return {
            "verificationStatus": "NOT_RUN",
            "reason": f"Seed manifest not found at {seed_manifest_path}. Run provision first.",
            "targetBinding": cfg.binding(),
        }
    manifest = json.loads(seed_manifest_path.read_text(encoding="utf-8"))
    validate_manifest_binding(manifest, cfg)

    c = client if client is not None else SeedClient(cfg)
    svc_resp = c.request("GET", "/api/v1/services?page=1&size=100")
    prod_resp = c.request("GET", "/api/v1/products?page=1&size=100")
    cat_resp = c.request("GET", "/api/v1/service-categories")

    def _total(resp: dict[str, Any]) -> int:
        data = resp.get("data")
        if isinstance(data, dict) and isinstance(data.get("pagination"), dict):
            return int(data["pagination"].get("totalItems", len(data.get("items") or [])))
        return len(_items(resp))

    manifest_offs = manifest.get("serviceOfferings") or {}
    manifest_prods = manifest.get("products") or {}
    unique_off_ids = {str(v.get("id")) for v in manifest_offs.values() if isinstance(v, dict) and v.get("id")}
    unique_prod_ids = {str(v.get("id")) for v in manifest_prods.values() if isinstance(v, dict) and v.get("id")}

    api_services_total = _total(svc_resp)
    api_products_total = _total(prod_resp)
    api_categories_total = _total(cat_resp)

    checks_failed: list[str] = []
    if len(unique_off_ids) != len(manifest_offs):
        checks_failed.append(
            f"Duplicate logical offerings in manifest: keys={len(manifest_offs)} != uniqueIds={len(unique_off_ids)}"
        )
    if api_services_total < len(unique_off_ids):
        checks_failed.append(
            f"API-visible services ({api_services_total}) < manifest unique offerings ({len(unique_off_ids)})"
        )
    if api_products_total < len(unique_prod_ids):
        checks_failed.append(
            f"API-visible products ({api_products_total}) < manifest unique products ({len(unique_prod_ids)})"
        )

    affiliated: dict[str, dict[str, str]] = {}
    verified_links = 0
    for key, product in manifest_prods.items():
        expected = product.get("installationOfferingId")
        if not expected and not product.get("installable"):
            continue
        merchant = product.get("merchantId")
        if not merchant or not expected or not product.get("installable"):
            checks_failed.append(f"{key}: incomplete installation link, refresh seed manifest")
            continue
        if merchant not in affiliated:
            query = urlencode({"merchantOrgId": merchant})
            rows = _items(c.request("GET", f"/api/v1/services/affiliated?{query}"))
            affiliated[merchant] = {row["id"]: row.get("category") for row in rows
                                    if row.get("priceType") == "FIXED"}
        live = c.request("GET", f"/api/v1/products/{product['id']}")["data"]
        category = product.get("expectedInstallCategory")
        if (not category or category != live.get("defaultInstallCategory")
                or not live.get("installable") or live.get("merchantId") != merchant
                or affiliated[merchant].get(expected) != category):
            checks_failed.append(f"{key}: installation offering unavailable for merchant")
        else:
            verified_links += 1

    journeys_count = 0
    if journey_manifest_path is not None and journey_manifest_path.exists():
        jm = json.loads(journey_manifest_path.read_text(encoding="utf-8"))
        journeys_count = len(jm.get("journeys") or {})

    return {
        "verificationStatus": "LIVE_VERIFIED" if not checks_failed else "FAILED",
        "targetBinding": cfg.binding(),
        "datasetVersion": manifest.get("datasetVersion"),
        "counts": {
            "manifestServiceCategories": len(manifest.get("serviceCategories") or {}),
            "apiServiceCategories": api_categories_total,
            "manifestOfferings": len(manifest_offs),
            "uniquePersistedOfferings": len(unique_off_ids),
            "apiVisibleServices": api_services_total,
            "manifestProducts": len(manifest_prods),
            "uniquePersistedProducts": len(unique_prod_ids),
            "apiVisibleProducts": api_products_total,
            "journeysRecorded": journeys_count,
            "verifiedInstallationLinks": verified_links,
        },
        "failedChecks": checks_failed,
    }


def main() -> int:
    seed_dir = Path(__file__).resolve().parent.parent
    biz_seed_path = seed_dir / "fixtures" / "demo-business-seed.json"
    media_dir = seed_dir / "media"
    cfg = build_target_config_from_env()
    try:
        validate_target_config(cfg)
    except DevAuthBlockedError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    out_path = Path(
        os.environ.get(
            "SEED_RESOLVED_MANIFEST_PATH",
            str(seed_dir / "reports" / "resolved-dev-seed.json"),
        )
    )
    existing = (
        json.loads(out_path.read_text(encoding="utf-8")) if out_path.exists() else None
    )
    out_path.parent.mkdir(parents=True, exist_ok=True)

    def _save(data: dict[str, Any]) -> None:
        atomic_write_json(out_path, data)

    resolved = provision_demo(
        biz_seed_path, media_dir, cfg, existing, checkpoint_cb=_save
    )
    print(
        f"SEED OK ({cfg.target_env}/{cfg.auth_mode}): {json.dumps(resolved['persistedCounts'])}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
