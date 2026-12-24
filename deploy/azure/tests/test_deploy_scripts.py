"""Automated tests for Azure deployment shell scripts & remote exit verification.

Runs without touching any real Azure VM or Docker daemon by mocking `docker` in PATH
(when bash is available) and validating script logic, `.env` parsing with `&` in Neon URLs,
immutable tag validation, `RUN_AI_MIGRATIONS=false`, failure propagation, and workflow YAML.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
API_AZURE_DIR = ROOT / "homecare-api" / "deploy" / "azure"
AI_AZURE_DIR = ROOT / "homecare-ai-agent" / "deploy" / "azure"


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

    fail_payload = json.dumps({"value": [{"message": "[ERROR] migration failed\nHOMECARE_REMOTE_EXIT=2\n"}]})
    rc, _ = parse_remote_exit(fail_payload)
    assert rc == 2, f"Expected 2, got {rc}"

    missing_sentinel = json.dumps({"value": [{"message": "az exited 0 but script crashed"}]})
    rc, _ = parse_remote_exit(missing_sentinel)
    assert rc == 1, f"Expected 1 when sentinel missing, got {rc}"
    print("PASS: test_remote_exit_parser")


def test_workflow_yaml_and_guards() -> None:
    import yaml

    workflow_files = [
        ROOT / "homecare-api" / ".github" / "workflows" / "azure-infrastructure.yml",
        ROOT / "homecare-api" / ".github" / "workflows" / "publish-images.yml",
        ROOT / "homecare-api" / ".github" / "workflows" / "deploy-azure.yml",
        ROOT / "homecare-ai-agent" / ".github" / "workflows" / "publish-image.yml",
        ROOT / "homecare-ai-agent" / ".github" / "workflows" / "deploy-azure.yml",
    ]
    for wf in workflow_files:
        text = wf.read_text(encoding="utf-8")
        doc = yaml.safe_load(text)
        assert isinstance(doc, dict) and "jobs" in doc, f"Invalid workflow YAML: {wf}"

        # Ensure no raw ${{ inputs.* }} is interpolated inside shell `run:` blocks
        for job_name, job in doc["jobs"].items():
            for step in job.get("steps", []):
                run_cmd = step.get("run", "")
                assert "${{ inputs." not in run_cmd, (
                    f"Untrusted inline inputs interpolation in {wf.name} job={job_name} step={step.get('name')}"
                )

    # Verify broken workflow_run chaining is removed and replaced by workflow_call
    for deploy_wf in [
        ROOT / "homecare-api" / ".github" / "workflows" / "deploy-azure.yml",
        ROOT / "homecare-ai-agent" / ".github" / "workflows" / "deploy-azure.yml",
    ]:
        doc = yaml.safe_load(deploy_wf.read_text(encoding="utf-8"))
        triggers = doc.get("on", doc.get(True, {}))
        assert "workflow_call" in triggers, f"Missing workflow_call in {deploy_wf}"
        assert "workflow_dispatch" in triggers, f"Missing workflow_dispatch in {deploy_wf}"
        assert "workflow_run" not in triggers, f"Broken workflow_run still present in {deploy_wf}"

    # Verify AI workflow fixed the `inputs.run_ai_migrations || true` bug
    ai_deploy_text = (ROOT / "homecare-ai-agent" / ".github" / "workflows" / "deploy-azure.yml").read_text(
        encoding="utf-8"
    )
    assert "inputs.run_ai_migrations || true" not in ai_deploy_text
    assert 'INPUT_RUN_MIGRATIONS}" == "false"' in ai_deploy_text

    # Verify no `source "${ENV_FILE}"` remains in any Azure deploy/healthcheck script
    for sh in [
        API_AZURE_DIR / "deploy.sh",
        API_AZURE_DIR / "rollback.sh",
        API_AZURE_DIR / "healthcheck.sh",
        AI_AZURE_DIR / "deploy.sh",
        AI_AZURE_DIR / "rollback.sh",
        AI_AZURE_DIR / "healthcheck.sh",
    ]:
        content = sh.read_text(encoding="utf-8")
        assert 'source "${ENV_FILE}"' not in content, f"Unsafe source of ENV_FILE in {sh}"
        assert 'source "${PREV_MANIFEST}"' not in content, f"Unsafe source of PREV_MANIFEST in {sh}"

    # Verify AZURE_ENV_FILE is NEVER passed in Run Command --parameters
    for deploy_wf in [
        ROOT / "homecare-api" / ".github" / "workflows" / "deploy-azure.yml",
        ROOT / "homecare-ai-agent" / ".github" / "workflows" / "deploy-azure.yml",
    ]:
        wf_text = deploy_wf.read_text(encoding="utf-8")
        assert "az keyvault secret set" in wf_text, f"Missing Key Vault sync in {deploy_wf}"
        assert "--file" in wf_text, f"Key Vault secret set must use --file (never --value arg) in {deploy_wf}"
        rc_section = wf_text.split("az vm run-command invoke", 1)[1]
        assert "AZURE_ENV_FILE" not in rc_section, f"Secret AZURE_ENV_FILE referenced in Run Command section of {deploy_wf}"

    # Verify every `${VAR:?required}` in compose.azure.yml (except runtime image tags) is validated in sync-env.ps1, deploy.sh, and deploy-azure.yml
    for label, az_dir, wf_path, runtime_tags in [
        ("api", API_AZURE_DIR, ROOT / "homecare-api" / ".github" / "workflows" / "deploy-azure.yml", {"BACKEND_IMAGE_TAG"}),
        ("ai", AI_AZURE_DIR, ROOT / "homecare-ai-agent" / ".github" / "workflows" / "deploy-azure.yml", {"AI_IMAGE_TAG"}),
    ]:
        compose_req = set(re.findall(r"\$\{([A-Z][A-Z0-9_]*):\?", (az_dir / "compose.azure.yml").read_text(encoding="utf-8"))) - runtime_tags
        for check_path in [az_dir / "sync-env.ps1", az_dir / "deploy.sh", wf_path]:
            txt = check_path.read_text(encoding="utf-8")
            missing = sorted(k for k in compose_req if k not in txt)
            assert not missing, f"[{label}] {check_path.name} missing required compose vars: {missing}"

    print("PASS: test_workflow_yaml_and_guards")


def find_working_bash() -> str | None:
    """Find Git Bash or Unix bash on Windows/Linux (excluding broken WSL shim)."""
    candidates = [
        r"C:\Program Files\Git\bin\bash.exe",
        r"C:\Program Files\Git\usr\bin\bash.exe",
        shutil.which("bash"),
    ]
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

    all_scripts = [
        API_AZURE_DIR / "deploy.sh",
        API_AZURE_DIR / "rollback.sh",
        API_AZURE_DIR / "healthcheck.sh",
        AI_AZURE_DIR / "deploy.sh",
        AI_AZURE_DIR / "rollback.sh",
        AI_AZURE_DIR / "healthcheck.sh",
    ]
    for sh in all_scripts:
        r = subprocess.run([bash, "-n", str(sh)], capture_output=True, text=True)
        assert r.returncode == 0, f"bash -n failed for {sh}: {r.stderr}"
    print("PASS: bash -n syntax check (all 6 scripts)")

    # Functional execution tests using mocked `docker` binary in temp PATH
    with tempfile.TemporaryDirectory(prefix="homecare-sh-test-") as td:
        tmp = Path(td)
        mock_bin = tmp / "bin"
        mock_bin.mkdir()
        docker_log = tmp / "docker.log"

        mock_docker = mock_bin / "docker"
        mock_docker.write_text(
            "#!/usr/bin/env bash\n"
            'echo "$*" >> "${MOCK_DOCKER_LOG}"\n'
            'if [[ "${MOCK_FAIL_MIGRATE:-false}" == "true" && "$*" == *"ai-migrate"* ]]; then\n'
            '  echo "alembic error" >&2\n'
            "  exit 17\n"
            "fi\n"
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

        ai_dir = tmp / "ai-agent"
        ai_dir.mkdir()
        shutil.copy(AI_AZURE_DIR / "deploy.sh", ai_dir / "deploy.sh")
        shutil.copy(AI_AZURE_DIR / "rollback.sh", ai_dir / "rollback.sh")
        shutil.copy(AI_AZURE_DIR / "healthcheck.sh", ai_dir / "healthcheck.sh")
        shutil.copy(AI_AZURE_DIR / "compose.azure.yml", ai_dir / "compose.azure.yml")

        # .env with unquoted `&` in Neon URL (would execute `touch pwned` if sourced!)
        pwn_marker = tmp / "pwned"
        env_file = ai_dir / ".env"
        valid_ai_env = (
            "GHCR_OWNER=tanh1603\n"
            "AI_DATABASE_URL=postgresql+asyncpg://u:p@ep.neon.tech/homecare_ai?sslmode=require&channel_binding=require\n"
            "AI_REDIS_URL=rediss://default:pw@redis.aivencloud.com:1234/0\n"
            "AI_RABBITMQ_URL=amqps://u:pw@host.cloudamqp.com/vhost\n"
            "AI_JWT_ISSUER=https://demo.supabase.co/auth/v1\n"
            "AI_JWKS_URL=https://demo.supabase.co/auth/v1/.well-known/jwks.json\n"
            "AI_GATEWAY_URL=http://gateway:8080\n"
            "AI_GATEWAY_SECRET=shared-secret-value\n"
            "LLM_PROVIDER=openai-compatible\n"
            "LLM_MODEL=gemini-3.1-flash-lite\n"
            "LLM_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai/\n"
            "LLM_API_KEY=llm-demo-key\n"
            f"DANGEROUS_TEST=foo&touch {pwn_marker.as_posix()}\n"
            "GHCR_USERNAME=tanh1603\n"
            "GHCR_READ_TOKEN=ghp_dummy_token_not_logged\n"
        )
        env_file.write_text(valid_ai_env, encoding="utf-8", newline="\n")

        # Spin up a tiny local HTTP server so REAL `curl` exercises IMDS + Key Vault sync end-to-end
        from http.server import BaseHTTPRequestHandler, HTTPServer
        import threading

        kv_state = {"secret_value": ""}

        class MockAzureHandler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def do_GET(self):
                if self.path.startswith("/imds"):
                    assert self.headers.get("Metadata") == "true"
                    body = json.dumps({"access_token": "mock-imds-token"}).encode("utf-8")
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(body)
                elif self.path.startswith("/secrets/homecare-ai-env"):
                    assert self.headers.get("Authorization") == "Bearer mock-imds-token"
                    body = json.dumps({"value": kv_state["secret_value"]}).encode("utf-8")
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_response(404)
                    self.end_headers()

        server = HTTPServer(("127.0.0.1", 0), MockAzureHandler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        mock_jq = mock_bin / "jq"
        mock_jq.write_text(
            "#!/usr/bin/env bash\n"
            'python -c "import json,sys; d=json.load(sys.stdin); k=sys.argv[1].lstrip(\'.\'); v=d.get(k); sys.exit(1) if v is None else sys.stdout.write(str(v))" "$2"\n',
            encoding="utf-8",
            newline="\n",
        )
        os.chmod(mock_jq, 0o755)

        # Convert Windows paths to POSIX paths for Git Bash
        def to_bash_path(p: Path) -> str:
            s = p.resolve().as_posix()
            if len(s) >= 2 and s[1] == ":":
                return f"/{s[0].lower()}{s[2:]}"
            return s

        base_env = os.environ.copy()
        base_env["PATH"] = f"{str(mock_bin)}{os.pathsep}{base_env.get('PATH', '')}"
        base_env["MOCK_DOCKER_LOG"] = to_bash_path(docker_log)
        base_env["HOMECARE_AI_DIR"] = to_bash_path(ai_dir)
        base_env["HOMECARE_AI_ENV_FILE"] = to_bash_path(env_file)

        # 1. Reject `latest` tag
        r_latest = subprocess.run(
            [bash, to_bash_path(ai_dir / "deploy.sh"), "latest"],
            env=base_env,
            capture_output=True,
            text=True,
        )
        assert r_latest.returncode != 0, "Expected `latest` tag to be rejected"
        assert not pwn_marker.exists(), ".env was evaluated as Bash!"

        # 2. Reject injected tag
        r_inj = subprocess.run(
            [bash, to_bash_path(ai_dir / "deploy.sh"), "sha-abcdef123456;id"],
            env=base_env,
            capture_output=True,
            text=True,
        )
        assert r_inj.returncode != 0, "Expected injected tag to be rejected"

        # 3. RUN_AI_MIGRATIONS=false skips ai-migrate and succeeds with `&` in .env
        docker_log.write_text("", encoding="utf-8")
        env_nomig = base_env.copy()
        env_nomig["RUN_AI_MIGRATIONS"] = "false"
        r_nomig = subprocess.run(
            [bash, to_bash_path(ai_dir / "deploy.sh"), "sha-abcdef123456"],
            env=env_nomig,
            capture_output=True,
            text=True,
        )
        assert r_nomig.returncode == 0, f"Expected success with RUN_AI_MIGRATIONS=false: {r_nomig.stderr}"
        assert not pwn_marker.exists(), ".env was evaluated as Bash!"
        assert "ghp_dummy_token_not_logged" not in (r_nomig.stdout + r_nomig.stderr), "Secret leaked to logs!"
        log_text = docker_log.read_text(encoding="utf-8")
        assert "ai-migrate" not in log_text, f"ai-migrate should be skipped when RUN_AI_MIGRATIONS=false: {log_text}"
        assert "up -d ai-api ai-worker" in log_text

        # 4. Failed migration aborts before `up -d` and propagates non-zero exit code
        docker_log.write_text("", encoding="utf-8")
        env_failmig = base_env.copy()
        env_failmig["RUN_AI_MIGRATIONS"] = "true"
        env_failmig["MOCK_FAIL_MIGRATE"] = "true"
        r_failmig = subprocess.run(
            [bash, to_bash_path(ai_dir / "deploy.sh"), "sha-111111222222"],
            env=env_failmig,
            capture_output=True,
            text=True,
        )
        assert r_failmig.returncode == 17, f"Expected migration exit 17, got {r_failmig.returncode}"
        log_fail = docker_log.read_text(encoding="utf-8")
        assert "up -d ai-api ai-worker" not in log_fail, "Should not start runtime after migration failure"
        # current.env should still point to the previous healthy tag, not the failed tag
        assert "sha-abcdef123456" in (ai_dir / "releases" / "current.env").read_text(encoding="utf-8")

        # 5. Key Vault sync with empty secret MUST fail and preserve existing valid .env untouched!
        kv_state["secret_value"] = ""
        env_kv_empty = base_env.copy()
        env_kv_empty["AZURE_KEY_VAULT_NAME"] = "kv-hc-dev-12345678"
        env_kv_empty["AZURE_KEY_VAULT_SECRET_NAME"] = "homecare-ai-env"
        env_kv_empty["AZURE_IMDS_ENDPOINT"] = f"http://127.0.0.1:{port}/imds"
        env_kv_empty["AZURE_KEY_VAULT_BASE_URL"] = f"http://127.0.0.1:{port}"
        r_kv_empty = subprocess.run(
            [bash, to_bash_path(ai_dir / "deploy.sh"), "sha-abcdef123456"],
            env=env_kv_empty,
            capture_output=True,
            text=True,
        )
        assert r_kv_empty.returncode != 0, "Expected empty Key Vault secret to fail"
        assert env_file.read_text(encoding="utf-8") == valid_ai_env, (
            "Existing valid .env was overwritten by empty Key Vault response!"
        )

        # 6. Key Vault sync with valid secret atomically replaces .env
        updated_env = valid_ai_env.replace("LLM_MODEL=gemini-3.1-flash-lite", "LLM_MODEL=gemini-3.1-flash-updated")
        kv_state["secret_value"] = updated_env
        env_kv_ok = base_env.copy()
        env_kv_ok["AZURE_KEY_VAULT_NAME"] = "kv-hc-dev-12345678"
        env_kv_ok["AZURE_KEY_VAULT_SECRET_NAME"] = "homecare-ai-env"
        env_kv_ok["AZURE_IMDS_ENDPOINT"] = f"http://127.0.0.1:{port}/imds"
        env_kv_ok["AZURE_KEY_VAULT_BASE_URL"] = f"http://127.0.0.1:{port}"
        env_kv_ok["RUN_AI_MIGRATIONS"] = "false"
        r_kv_ok = subprocess.run(
            [bash, to_bash_path(ai_dir / "deploy.sh"), "sha-abcdef123456"],
            env=env_kv_ok,
            capture_output=True,
            text=True,
        )
        server.shutdown()
        assert r_kv_ok.returncode == 0, f"Expected Key Vault sync success: {r_kv_ok.stderr}"
        assert "gemini-3.1-flash-updated" in env_file.read_text(encoding="utf-8")

        print("PASS: bash functional tests (& in .env, tag validation, RUN_AI_MIGRATIONS=false, failure propagation, Key Vault atomic sync & empty-overwrite guard)")


if __name__ == "__main__":
    test_remote_exit_parser()
    test_workflow_yaml_and_guards()
    test_bash_scripts_execution()
    print("\nALL DEPLOY SCRIPT & WORKFLOW TESTS PASSED.")
