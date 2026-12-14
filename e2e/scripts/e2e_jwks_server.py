#!/usr/bin/env python3
"""Minimal local RS256 OIDC/JWKS server for isolated homecare-e2e Docker runs.

Zero external Python dependencies: uses stdlib + system openssl to generate an
ephemeral 2048-bit RSA keypair on startup, serve /.well-known/jwks.json, and
mint RS256 JWTs for synthetic E2E test identities.
"""

from __future__ import annotations

import base64
import json
import os
import subprocess
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _int_to_b64url(value: int) -> str:
    byte_len = max(1, (value.bit_length() + 7) // 8)
    return _b64url(value.to_bytes(byte_len, "big"))


class EphemeralRsaSigner:
    def __init__(self, kid: str = "e2e-rsa-1") -> None:
        self.kid = kid
        self._tmpdir = tempfile.TemporaryDirectory(prefix="homecare-e2e-jwks-")
        self.private_key_path = Path(self._tmpdir.name) / "private.pem"
        subprocess.run(
            ["openssl", "genrsa", "-out", str(self.private_key_path), "2048"],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        mod_out = subprocess.check_output(
            ["openssl", "rsa", "-in", str(self.private_key_path), "-modulus", "-noout"],
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        modulus_hex = mod_out.split("=", 1)[1].strip()
        self.n_b64 = _int_to_b64url(int(modulus_hex, 16))
        self.e_b64 = _int_to_b64url(65537)

    def jwks(self) -> dict[str, Any]:
        return {
            "keys": [
                {
                    "kty": "RSA",
                    "use": "sig",
                    "alg": "RS256",
                    "kid": self.kid,
                    "n": self.n_b64,
                    "e": self.e_b64,
                }
            ]
        }

    def sign_jwt(self, payload: dict[str, Any]) -> str:
        header = {"alg": "RS256", "typ": "JWT", "kid": self.kid}
        signing_input = (
            f"{_b64url(json.dumps(header, separators=(',', ':')).encode('utf-8'))}."
            f"{_b64url(json.dumps(payload, separators=(',', ':')).encode('utf-8'))}"
        ).encode("ascii")
        sig = subprocess.check_output(
            ["openssl", "dgst", "-sha256", "-sign", str(self.private_key_path)],
            input=signing_input,
            stderr=subprocess.DEVNULL,
        )
        return f"{signing_input.decode('ascii')}.{_b64url(sig)}"


SIGNER = EphemeralRsaSigner()
ISSUER = os.environ.get("E2E_JWT_ISSUER", "http://e2e-jwks:8090/auth/v1")
AUDIENCE = os.environ.get("E2E_JWT_AUDIENCE", "authenticated")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return  # Never log tokens or noisy access lines

    def _send_json(self, status: int, body: dict[str, Any]) -> None:
        raw = json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        if self.path == "/health":
            self._send_json(200, {"status": "UP", "issuer": ISSUER})
            return
        if self.path in ("/auth/v1/.well-known/jwks.json", "/.well-known/jwks.json"):
            self._send_json(200, SIGNER.jwks())
            return
        self._send_json(404, {"error": "not_found"})

    def do_POST(self) -> None:  # noqa: N802
        if self.path != "/e2e/token":
            self._send_json(404, {"error": "not_found"})
            return
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
        now = int(time.time())
        ttl = int(body.get("expires_in", 3600))
        roles = body.get("roles") or ["CUSTOMER"]
        permissions = body.get("permissions") or []
        user_status = body.get("user_status", "ACTIVE")
        sub = str(body.get("sub", ""))
        email = str(body.get("email", ""))
        full_name = str(body.get("full_name", email or "E2E User"))
        if not sub:
            self._send_json(400, {"error": "sub is required"})
            return
        claims: dict[str, Any] = {
            "iss": ISSUER,
            "sub": sub,
            "aud": AUDIENCE,
            "email": email,
            "role": "authenticated",
            "iat": now,
            "exp": now + ttl,
            "user_status": user_status,
            "app_metadata": {
                "provider": "e2e-local-jwks",
                "user_roles": roles,
                "permissions": permissions,
                "user_status": user_status,
            },
            "user_metadata": {
                "full_name": full_name,
                "name": full_name,
            },
        }
        token = SIGNER.sign_jwt(claims)
        self._send_json(
            200,
            {
                "access_token": token,
                "token_type": "bearer",
                "expires_in": ttl,
                "sub": sub,
            },
        )


def main() -> None:
    port = int(os.environ.get("PORT", "8090"))
    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    server.serve_forever()


if __name__ == "__main__":
    main()
