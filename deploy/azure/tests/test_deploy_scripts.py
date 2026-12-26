"""Automated tests for homecare-api Azure deployment shell scripts & workflows.

Self-contained inside homecare-api (no sibling repository required).
Mocks `docker` in PATH and spins up a local IMDS/Key Vault HTTP stub to validate
bash syntax, `.env` parsing with `&` in Neon URLs, immutable tag validation,
Key Vault atomic sync & empty-overwrite guard, and workflow YAML invariants.
"""

from __future__ import annotations  # noqa: I001

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading

API_ROOT = Path(__file__).resolve().parents[3]
API_AZURE_DIR = API_ROOT / "deploy" / "azure"
API_WORKFLOWS_DIR = API_ROOT / ".github" / "workflows"


def parse_remote_exit(raw_json: str) -> tuple[int, str]:
    """Exact mirror of the remote exit parser embedded in deploy-azure.yml."""
    data = json.loads(raw_json)
    messages = [item.get("message", "") for item in data.get("value", [])]
    combined = "\n".join(messages)
    matches = re.findall(r"HOMECARE_REMOTE_EXIT=(\d+)", combined)
    if not matches:
        return 1, combined
    return int(matches[-1]), combined


def test_remote_exit_parser() -> None:
    ok_payload = json.dumps({"value": [{"message": "[OK] deployed\nHOMECARE_REMOTE_EXIT=0\n"}]})
    rc, _ = parse_remote_exit(ok_payload)
    assert rc == 0, f"Expected 0, got {rc}"

    fail_payload = json.dumps({"value": [{"message": "[ERROR] deploy failed\nHOMECARE_REMOTE_EXIT=2\n"}]})
    rc, _ = parse_remote_exit(fail_payload)
    assert rc == 2, f"Expected 2, got {rc}"

    missing_sentinel = json.dumps({"value": [{"message": "az exited 0 but script crashed"}]})
    rc, _ = parse_remote_exit(missing_sentinel)
    assert rc == 1, f"Expected 1 when sentinel missing, got {rc}"
    print("PASS: test_remote_exit_parser")


def test_workflow_yaml_and_guards() -> None:
    import yaml

    workflow_files = [
        API_WORKFLOWS_DIR / "azure-infrastructure.yml",
        API_WORKFLOWS_DIR / "publish-images.yml",
        API_WORKFLOWS_DIR / "deploy-azure.yml",
    ]
    for wf in workflow_files:
        doc = yaml.safe_load(wf.read_text(encoding="utf-8"))
        assert isinstance(doc, dict) and "jobs" in doc, f"Invalid workflow YAML: {wf}"

        for job_name, job in doc["jobs"].items():
            for step in job.get("steps", []):
                run_cmd = step.get("run", "")
                assert "${{ inputs." not in run_cmd, (
                    f"Untrusted inline inputs interpolation in {wf.name} job={job_name} step={step.get('name')}"
                )

    deploy_wf = API_WORKFLOWS_DIR / "deploy-azure.yml"
    doc = yaml.safe_load(deploy_wf.read_text(encoding="utf-8"))
    triggers = doc.get("on", doc.get(True, {}))
    assert "workflow_call" in triggers, f"Missing workflow_call in {deploy_wf}"
    assert "workflow_dispatch" in triggers, f"Missing workflow_dispatch in {deploy_wf}"
    assert "workflow_run" not in triggers, f"Broken workflow_run still present in {deploy_wf}"

    for sh in [
        API_AZURE_DIR / "deploy.sh",
        API_AZURE_DIR / "rollback.sh",
        API_AZURE_DIR / "healthcheck.sh",
    ]:
        content = sh.read_text(encoding="utf-8")
        assert 'source "${ENV_FILE}"' not in content, f"Unsafe source of ENV_FILE in {sh}"
        assert 'source "${PREV_MANIFEST}"' not in content, f"Unsafe source of PREV_MANIFEST in {sh}"

    wf_text = deploy_wf.read_text(encoding="utf-8")
    assert "az keyvault secret set" in wf_text, f"Missing Key Vault sync in {deploy_wf}"
    assert "--file" in wf_text, f"Key Vault secret set must use --file in {deploy_wf}"
    rc_section = wf_text.split("az vm run-command invoke", 1)[1]
    assert "AZURE_ENV_FILE" not in rc_section, f"Secret AZURE_ENV_FILE referenced in Run Command section of {deploy_wf}"

    compose_req = set(
        re.findall(r"\$\{([A-Z][A-Z0-9_]*):\?", (API_AZURE_DIR / "compose.azure.yml").read_text(encoding="utf-8"))
    ) - {"BACKEND_IMAGE_TAG"}
    for check_path in [API_AZURE_DIR / "sync-env.ps1", API_AZURE_DIR / "deploy.sh", deploy_wf]:
        txt = check_path.read_text(encoding="utf-8")
        missing = sorted(k for k in compose_req if k not in txt)
        assert not missing, f"[api] {check_path.name} missing required compose vars: {missing}"

    print("PASS: test_workflow_yaml_and_guards")


def find_working_bash() -> str | None:
    """Find Git Bash or Unix bash on Windows/Linux (excluding broken WSL shim)."""
    candidates: list[str | None] = []
    git_exe = shutil.which("git")
    if git_exe:
        git_root = Path(git_exe).resolve().parents[1]
        candidates.extend([str(git_root / "bin" / "bash.exe"), str(git_root / "usr" / "bin" / "bash.exe")])
    candidates.append(shutil.which("bash"))
    for cand in candidates:
        if not cand or not Path(cand).exists():
            continue
        if "System32" in cand:
            continue
        try:
            r = subprocess.run([cand, "-c", "echo ok"], capture_output=True, text=True, timeout=5)
            if r.returncode == 0 and r.stdout.strip() == "ok":
                return cand
        except Exception:
            continue
    return None


def test_bash_scripts_execution() -> None:
    bash = find_working_bash()
    if not bash:
        print("SKIP: No working bash found on host")
        return

    for sh in [
        API_AZURE_DIR / "deploy.sh",
        API_AZURE_DIR / "rollback.sh",
        API_AZURE_DIR / "healthcheck.sh",
        API_AZURE_DIR / "vm-audit.sh",
        API_AZURE_DIR / "verify-backup-restore.sh",
    ]:
        r = subprocess.run([bash, "-n", str(sh)], capture_output=True, text=True)
        assert r.returncode == 0, f"bash -n failed for {sh}: {r.stderr}"
    print("PASS: bash -n syntax check (all 5 homecare-api scripts)")

    with tempfile.TemporaryDirectory(prefix="homecare-api-sh-test-") as td:
        tmp = Path(td)
        mock_bin = tmp / "bin"
        mock_bin.mkdir()
        docker_log = tmp / "docker.log"

        mock_docker = mock_bin / "docker"
        mock_docker.write_text(
            "#!/usr/bin/env bash\n"
            'echo "$*" >> "${MOCK_DOCKER_LOG}"\n'
            'if [[ "$1" == "inspect" ]]; then\n'
            '  echo "healthy"\n'
            "  exit 0\n"
            "fi\n"
            'if [[ "$1" == "exec" ]]; then\n'
            "  exit 0\n"
            "fi\n"
            "exit 0\n",
            encoding="utf-8",
            newline="\n",
        )
        os.chmod(mock_docker, 0o755)

        def to_bash_path(p: Path) -> str:
            s = p.resolve().as_posix()
            if len(s) >= 2 and s[1] == ":":
                return f"/{s[0].lower()}{s[2:]}"
            return s

        py_exe = to_bash_path(Path(sys.executable))
        mock_jq = mock_bin / "jq"
        mock_jq.write_text(
            "#!/usr/bin/env bash\n"
            f'"{py_exe}" -c "import json,sys; d=json.load(sys.stdin); k=sys.argv[1].lstrip(\'.\'); v=d.get(k); sys.exit(1) if v is None else sys.stdout.write(str(v))" "$2"\n',
            encoding="utf-8",
            newline="\n",
        )
        os.chmod(mock_jq, 0o755)

        api_dir = tmp / "api"
        api_dir.mkdir()
        for fname in ("deploy.sh", "rollback.sh", "compose.azure.yml", "Caddyfile"):
            shutil.copy(API_AZURE_DIR / fname, api_dir / fname)
        # Stub healthcheck.sh so functional test focuses on deploy.sh without hitting live HTTPS
        (api_dir / "healthcheck.sh").write_text("#!/usr/bin/env bash\necho HEALTH_OK\nexit 0\n", encoding="utf-8", newline="\n")
        os.chmod(api_dir / "healthcheck.sh", 0o755)

        pwn_marker = tmp / "pwned"
        env_file = api_dir / ".env"
        valid_api_env = (
            "GHCR_OWNER=tanh1603\n"
            "HOMECARE_DOMAIN=homecare-api-uit.eastasia.cloudapp.azure.com\n"
            "EUREKA_USERNAME=eureka\n"
            "EUREKA_PASSWORD=eureka-pw\n"
            "REDIS_URL=rediss://default:pw@redis.aivencloud.com:1234/0\n"
            "RABBITMQ_URL=amqps://u:pw@host.cloudamqp.com/vhost\n"
            "INTERNAL_GATEWAY_SECRET=gw-secret\n"
            "INTERNAL_WORKLOAD_TOKEN=wl-token\n"
            "CORS_ALLOWED_ORIGINS=https://homecare.example.com\n"
            "HOUSEHOLD_DB_URL=jdbc:postgresql://ep.neon.tech/household_db?sslmode=require&channel_binding=require\n"
            "HOUSEHOLD_DB_USER=u\n"
            "HOUSEHOLD_DB_PASSWORD=p\n"
            "PROVIDER_DB_URL=jdbc:postgresql://ep.neon.tech/provider_db?sslmode=require\n"
            "PROVIDER_DB_USER=u\n"
            "PROVIDER_DB_PASSWORD=p\n"
            "BOOKING_DB_URL=jdbc:postgresql://ep.neon.tech/booking_db?sslmode=require\n"
            "BOOKING_DB_USER=u\n"
            "BOOKING_DB_PASSWORD=p\n"
            "COMMERCE_DB_URL=jdbc:postgresql://ep.neon.tech/commerce_db?sslmode=require\n"
            "COMMERCE_DB_USER=u\n"
            "COMMERCE_DB_PASSWORD=p\n"
            "REVIEW_DB_URL=jdbc:postgresql://ep.neon.tech/review_db?sslmode=require\n"
            "REVIEW_DB_USER=u\n"
            "REVIEW_DB_PASSWORD=p\n"
            "NOTIFICATION_DB_URL=jdbc:postgresql://ep.neon.tech/notification_db?sslmode=require\n"
            "NOTIFICATION_DB_USER=u\n"
            "NOTIFICATION_DB_PASSWORD=p\n"
            "MEDIA_DB_URL=jdbc:postgresql://ep.neon.tech/media_db?sslmode=require\n"
            "MEDIA_DB_USER=u\n"
            "MEDIA_DB_PASSWORD=p\n"
            "SUPABASE_URL=https://demo.supabase.co\n"
            "SUPABASE_SECRET_KEY=sb-secret\n"
            "SUPABASE_JWKS_URI=https://demo.supabase.co/auth/v1/.well-known/jwks.json\n"
            "SUPABASE_JWT_ISSUER=https://demo.supabase.co/auth/v1\n"
            "VNPAY_TMN_CODE=HOMECARE01\n"
            "VNPAY_HASH_SECRET=vnpay-secret\n"
            "VNPAY_RETURN_URL=https://homecare.example.com/payment-result\n"
            f"DANGEROUS_TEST=foo&touch {pwn_marker.as_posix()}\n"
            "GHCR_USERNAME=tanh1603\n"
            "GHCR_READ_TOKEN=ghp_dummy_token_not_logged\n"
        )
        env_file.write_text(valid_api_env, encoding="utf-8", newline="\n")

        kv_state = {"secret_value": ""}

        class MockAzureHandler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def do_GET(self):
                if self.path.startswith("/imds"):
                    assert self.headers.get("Metadata") == "true"
                    body = json.dumps({"access_token": "mock-imds-token"}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                elif self.path.startswith("/secrets/homecare-api-env"):
                    assert self.headers.get("Authorization") == "Bearer mock-imds-token"
                    body = json.dumps({"value": kv_state["secret_value"]}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.end_headers()

        server = ThreadingHTTPServer(("127.0.0.1", 0), MockAzureHandler)
        port = server.server_address[1]
        threading.Thread(target=server.serve_forever, daemon=True).start()

        base_env = os.environ.copy()
        base_env["PATH"] = f"{str(mock_bin)}{os.pathsep}{base_env.get('PATH', '')}"
        base_env["MOCK_DOCKER_LOG"] = to_bash_path(docker_log)
        base_env["HOMECARE_API_DIR"] = to_bash_path(api_dir)
        base_env["HOMECARE_API_ENV_FILE"] = to_bash_path(env_file)

        # 1. Reject `latest` tag
        r_latest = subprocess.run([bash, to_bash_path(api_dir / "deploy.sh"), "latest"], env=base_env, capture_output=True, text=True)
        assert r_latest.returncode != 0, "Expected `latest` tag to be rejected"
        assert not pwn_marker.exists(), ".env was evaluated as Bash!"

        # 2. Reject injected tag
        r_inj = subprocess.run([bash, to_bash_path(api_dir / "deploy.sh"), "sha-abcdef123456;id"], env=base_env, capture_output=True, text=True)
        assert r_inj.returncode != 0, "Expected injected tag to be rejected"

        # 3. Valid deploy succeeds with `&` in Neon URL and zero secret leakage
        r_ok = subprocess.run([bash, to_bash_path(api_dir / "deploy.sh"), "sha-abcdef123456"], env=base_env, capture_output=True, text=True)
        assert r_ok.returncode == 0, f"Expected deploy success: {r_ok.stderr}"
        assert not pwn_marker.exists(), ".env was evaluated as Bash!"
        assert "ghp_dummy_token_not_logged" not in (r_ok.stdout + r_ok.stderr), "Secret leaked to logs!"
        assert "sha-abcdef123456" in (api_dir / "releases" / "current.env").read_text(encoding="utf-8")

        # 4. Empty Key Vault secret fails and preserves existing .env untouched
        kv_state["secret_value"] = ""
        env_kv_empty = base_env.copy()
        env_kv_empty["AZURE_KEY_VAULT_NAME"] = "kv-hc-dev-12345678"
        env_kv_empty["AZURE_KEY_VAULT_SECRET_NAME"] = "homecare-api-env"
        env_kv_empty["AZURE_IMDS_ENDPOINT"] = f"http://127.0.0.1:{port}/imds"
        env_kv_empty["AZURE_KEY_VAULT_BASE_URL"] = f"http://127.0.0.1:{port}"
        r_kv_empty = subprocess.run([bash, to_bash_path(api_dir / "deploy.sh"), "sha-abcdef123456"], env=env_kv_empty, capture_output=True, text=True)
        assert r_kv_empty.returncode != 0, "Expected empty Key Vault secret to fail"
        assert env_file.read_text(encoding="utf-8") == valid_api_env, "Existing valid .env was overwritten!"

        # 5. Valid Key Vault secret atomically replaces .env
        kv_state["secret_value"] = valid_api_env.replace("VNPAY_TMN_CODE=HOMECARE01", "VNPAY_TMN_CODE=HOMECARE02")
        env_kv_ok = env_kv_empty.copy()
        r_kv_ok = subprocess.run([bash, to_bash_path(api_dir / "deploy.sh"), "sha-abcdef123456"], env=env_kv_ok, capture_output=True, text=True)
        server.shutdown()
        server.server_close()
        assert r_kv_ok.returncode == 0, f"Expected Key Vault sync success: {r_kv_ok.stderr}"
        assert "VNPAY_TMN_CODE=HOMECARE02" in env_file.read_text(encoding="utf-8")

        print("PASS: homecare-api bash functional tests (& in .env, tag validation, Key Vault atomic sync & empty-overwrite guard)")


def test_phase2_azure_readiness_guards() -> None:
    import yaml

    # S10/S11: Feature flags & internal management port in compose.azure.yml
    compose_txt = (API_AZURE_DIR / "compose.azure.yml").read_text(encoding="utf-8")
    for required_flag in (
        "HOMECARE_CACHE_CATEGORIES",
        "HOMECARE_CACHE_TTL",
        "HOMECARE_QUOTA_ENABLED",
        "GATEWAY_SPRING_PROFILES:-resilience",
        "MANAGEMENT_SERVER_PORT",
    ):
        assert required_flag in compose_txt, f"Missing S10/S11 flag in compose.azure.yml: {required_flag}"

    # S13: Neon DB connection pool budget across 7 API services (steady <= 25)
    pool_defaults = [int(v) for v in re.findall(r"SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE:\s*\$\{[A-Z0-9_]+:-(\d+)\}", compose_txt)]
    assert len(pool_defaults) == 7, f"Expected 7 service DB pools, found {len(pool_defaults)}"
    assert sum(pool_defaults) <= 25, f"DB connection pool sum {sum(pool_defaults)} exceeds steady budget 25"

    # S12: Opt-in lightweight monitoring overlay stays <= 1024M and localhost-only
    mon_doc = yaml.safe_load((API_AZURE_DIR / "compose.monitoring.azure.yml").read_text(encoding="utf-8"))
    total_mon_mb = 0
    for svc_name, svc in mon_doc.get("services", {}).items():
        for port_map in svc.get("ports", []):
            assert str(port_map).startswith("127.0.0.1:"), f"Monitoring service {svc_name} must bind 127.0.0.1 only: {port_map}"
        mem = str(svc.get("deploy", {}).get("resources", {}).get("limits", {}).get("memory", "0M"))
        assert mem.endswith("M"), f"Expected M unit for {svc_name} memory limit: {mem}"
        total_mon_mb += int(mem[:-1])
    assert total_mon_mb <= 1024, f"Monitoring overlay memory {total_mon_mb}M exceeds 1024M lightweight budget"

    # S22: verify-backup-restore.sh must never source .env
    backup_txt = (API_AZURE_DIR / "verify-backup-restore.sh").read_text(encoding="utf-8")
    assert 'source "${ENV_FILE}"' not in backup_txt, "Unsafe source of ENV_FILE in verify-backup-restore.sh"
    assert "pg_restore --list" in backup_txt, "verify-backup-restore.sh must verify archive TOC"

    # S16: Kubernetes Azure CI/CD workflow invariants
    k8s_wf = yaml.safe_load((API_WORKFLOWS_DIR / "deploy-kubernetes-azure.yml").read_text(encoding="utf-8"))
    triggers = k8s_wf.get("on", k8s_wf.get(True, {}))
    assert list(triggers.keys()) == ["workflow_dispatch"], "deploy-kubernetes-azure.yml must be manual workflow_dispatch only"
    assert triggers["workflow_dispatch"]["inputs"]["dry_run"]["default"] is True, "dry_run must default to true"
    for job in k8s_wf["jobs"].values():
        for step in job.get("steps", []):
            assert "${{ inputs." not in step.get("run", ""), "Untrusted inline inputs interpolation in deploy-kubernetes-azure.yml"
    print(f"PASS: test_phase2_azure_readiness_guards (pools={sum(pool_defaults)}, monitoring={total_mon_mb}M)")


if __name__ == "__main__":
    test_remote_exit_parser()
    test_workflow_yaml_and_guards()
    test_bash_scripts_execution()
    test_phase2_azure_readiness_guards()
    print("\nALL HOMECARE-API DEPLOY SCRIPT & WORKFLOW TESTS PASSED.")
