"""Regression tests for dev.sh Compose subcommands using a mocked docker binary."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import tempfile

REPO_ROOT = Path(__file__).resolve().parent.parent
DEV_SH = REPO_ROOT / "dev.sh"


def find_bash() -> str:
    candidates: list[str | None] = []
    git_exe = shutil.which("git")
    if git_exe:
        git_root = Path(git_exe).resolve().parents[1]
        candidates.extend([str(git_root / "bin" / "bash.exe"), str(git_root / "usr" / "bin" / "bash.exe")])
    candidates.append(shutil.which("bash"))
    for cand in candidates:
        if not cand or not Path(cand).exists() or "System32" in cand:
            continue
        r = subprocess.run([cand, "-c", "echo ok"], capture_output=True, text=True, timeout=5)
        if r.returncode == 0 and r.stdout.strip() == "ok":
            return cand
    raise RuntimeError("No working bash binary found")


def to_posix(p: Path) -> str:
    s = p.resolve().as_posix()
    if len(s) >= 2 and s[1] == ":":
        return f"/{s[0].lower()}{s[2:]}"
    return s


def test_dev_sh_compose_commands() -> None:
    bash = find_bash()
    with tempfile.TemporaryDirectory(prefix="homecare-devsh-test-") as td:
        tmp = Path(td)
        mock_bin = tmp / "bin"
        mock_bin.mkdir()
        docker_log = tmp / "docker.log"
        custom_env = tmp / "custom.env"
        custom_env.write_text("HOMECARE_ENV=test\nHOMECARE_NETWORK_NAME=homecare-test-shared\n", encoding="utf-8")

        mock_docker = mock_bin / "docker"
        mock_docker.write_text(
            "#!/usr/bin/env bash\n"
            'echo "$*" >> "${MOCK_DOCKER_LOG}"\n'
            'exit "${MOCK_DOCKER_RC:-0}"\n',
            encoding="utf-8",
            newline="\n",
        )
        os.chmod(mock_docker, 0o755)

        def run_dev(*args: str, rc_override: int = 0) -> tuple[subprocess.CompletedProcess[str], str]:
            docker_log.write_text("", encoding="utf-8")
            env = os.environ.copy()
            env["PATH"] = f"{str(mock_bin)}{os.pathsep}{env.get('PATH', '')}"
            env["MOCK_DOCKER_LOG"] = to_posix(docker_log)
            env["MOCK_DOCKER_RC"] = str(rc_override)
            r = subprocess.run(
                [bash, to_posix(DEV_SH), *args],
                cwd=REPO_ROOT,
                env=env,
                capture_output=True,
                text=True,
            )
            return r, docker_log.read_text(encoding="utf-8")

        # 1. compose-logs (non-follow) must NOT fail with `exec: compose_cmd: not found`
        r1, log1 = run_dev("compose-logs", "gateway", "--env-file", to_posix(custom_env))
        assert r1.returncode == 0, f"compose-logs failed ({r1.returncode}): {r1.stderr}"
        assert "compose --env-file" in log1 and "logs --tail 80 gateway" in log1

        # 2. compose-logs --follow propagates -f and non-zero exit code
        r2, log2 = run_dev("compose-logs", "gateway", "-f", "--env-file", to_posix(custom_env), rc_override=3)
        assert r2.returncode == 3, f"Expected exit 3, got {r2.returncode}"
        assert "logs --tail 80 -f gateway" in log2

        # 3. compose-status filters by custom network from --env-file
        r3, log3 = run_dev("compose-status", "--env-file", to_posix(custom_env))
        assert r3.returncode == 0, f"compose-status failed: {r3.stderr}"
        assert "ps --filter network=homecare-test-shared" in log3

        # 4. compose-stop stops observability, app, and infra with --env-file
        r4, log4 = run_dev("compose-stop", "--env-file", to_posix(custom_env))
        assert r4.returncode == 0, f"compose-stop failed: {r4.stderr}"
        assert "compose.observability.yml --profile observability stop" in log4
        assert "compose.app.yml stop" in log4
        assert "compose.infra.yml stop" in log4

        # 5. full passes --env-file to all 3 compose files and checks network
        r5, log5 = run_dev("full", "--env-file", to_posix(custom_env))
        assert r5.returncode == 0, f"full failed: {r5.stderr}"
        assert "network inspect homecare-test-shared" in log5
        assert log5.count("--env-file") >= 3

        # 6. infra / monitoring / telemetry / observability do not fail with exec: compose_cmd
        for cmd in ("infra", "monitoring", "telemetry", "observability"):
            rc_res, _ = run_dev(cmd, "--env-file", to_posix(custom_env))
            assert rc_res.returncode == 0, f"{cmd} failed ({rc_res.returncode}): {rc_res.stderr}"

    print("PASS: dev.sh compose-logs, --follow, compose-status, compose-stop, full, and custom --env-file")


if __name__ == "__main__":
    test_dev_sh_compose_commands()
    print("\nALL DEV.SH REGRESSION TESTS PASSED.")
