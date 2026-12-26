"""Regression tests for deploy/azure/cloud-init.yml POSIX (/bin/sh, dash) compatibility.

Validates:
1. No Bash-only syntax (`pipefail`, `[[ ... ]]`) in string-form cloud-init `runcmd`.
2. Syntax check (`-n`) and mocked functional execution under a POSIX shell
   (prefers `dash` on host or via Docker; falls back to POSIX `sh --posix`).
3. Fresh install, idempotent repeat, missing-plugin recovery, and failure propagation.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

API_ROOT = Path(__file__).resolve().parents[3]
CLOUD_INIT = API_ROOT / "deploy" / "azure" / "cloud-init.yml"


def extract_runcmd() -> str:
    doc = yaml.safe_load(CLOUD_INIT.read_text(encoding="utf-8"))
    assert isinstance(doc, dict) and "runcmd" in doc, "cloud-init.yml missing runcmd"
    assert isinstance(doc["runcmd"][0], str), "Expected string-form runcmd"
    return doc["runcmd"][0]


def test_static_posix_guards() -> None:
    script = extract_runcmd()
    assert "set -eu" in script, "runcmd must enable set -eu"
    assert "pipefail" not in script, "runcmd must NOT use Bash-only 'set -o pipefail'"
    assert "[[" not in script, "runcmd must NOT use Bash-only '[[' test syntax"
    assert "DEBIAN_FRONTEND=noninteractive" in script, "runcmd must set DEBIAN_FRONTEND=noninteractive"
    print("PASS: cloud-init static POSIX checks")


def git_root_dir() -> Path | None:
    git_exe = shutil.which("git")
    return Path(git_exe).resolve().parents[1] if git_exe else None


def find_git_sh_candidates() -> list[str]:
    candidates: list[str] = []
    git_root = git_root_dir()
    if git_root:
        for rel in ("bin/sh.exe", "usr/bin/sh.exe"):
            p = git_root / rel
            if p.exists():
                candidates.append(str(p))
    sh_exe = shutil.which("sh")
    if sh_exe and "System32" not in sh_exe:
        candidates.append(sh_exe)
    return candidates


def find_posix_shell() -> tuple[list[str], str]:
    """Return (command_prefix, label) for a POSIX shell. Prefers dash."""
    dash = shutil.which("dash")
    if dash:
        return [dash], f"host dash ({dash})"

    # Check if Docker has a local image containing /bin/dash (avoid pulling over network)
    docker = shutil.which("docker")
    if docker:
        for img in ("ubuntu:24.04", "debian:bookworm-slim", "python:3.12-slim"):
            probe = subprocess.run(
                [docker, "image", "inspect", img],
                capture_output=True,
                text=True,
            )
            if probe.returncode == 0:
                dash_chk = subprocess.run(
                    [docker, "run", "--rm", img, "dash", "-c", "echo ok"],
                    capture_output=True,
                    text=True,
                )
                if dash_chk.returncode == 0 and dash_chk.stdout.strip() == "ok":
                    return [docker, "run", "--rm", "-i", img, "dash"], f"docker dash ({img})"

    for cand in find_git_sh_candidates():
        if Path(cand).exists():
            r = subprocess.run([cand, "--posix", "-c", "echo ok"], capture_output=True, text=True)
            if r.returncode == 0 and r.stdout.strip() == "ok":
                return [cand, "--posix"], f"POSIX sh --posix ({cand})"

    raise RuntimeError("No POSIX shell (dash or sh --posix) available to validate cloud-init.yml")


def test_posix_syntax_and_mocked_execution() -> None:
    script = extract_runcmd()
    shell_cmd, shell_label = find_posix_shell()
    print(f"INFO: Testing cloud-init runcmd using {shell_label}")

    # 1. Syntax check with -n
    if shell_cmd[0].endswith("docker") or shell_cmd[0].endswith("docker.exe"):
        syn = subprocess.run(shell_cmd + ["-n"], input=script, capture_output=True, text=True)
    else:
        with tempfile.NamedTemporaryFile("w", suffix=".sh", delete=False, encoding="utf-8", newline="\n") as tf:
            tf.write(script)
            tf_path = tf.name
        try:
            syn = subprocess.run(shell_cmd + ["-n", tf_path], capture_output=True, text=True)
        finally:
            os.unlink(tf_path)
    assert syn.returncode == 0, f"POSIX syntax check failed ({shell_label}): {syn.stderr}"
    print(f"PASS: cloud-init POSIX -n syntax check ({shell_label})")

    # 2. Functional mocked execution (rewrite root system paths to a temp sandbox dir)
    with tempfile.TemporaryDirectory(prefix="homecare-cloudinit-") as td:
        tmp = Path(td)
        sandbox = tmp / "rootfs"
        (sandbox / "etc" / "apt" / "keyrings").mkdir(parents=True)
        (sandbox / "etc" / "apt" / "sources.list.d").mkdir(parents=True)
        (sandbox / "etc").mkdir(exist_ok=True)
        (sandbox / "etc" / "os-release").write_text('VERSION_CODENAME="noble"\n', encoding="utf-8", newline="\n")

        mock_bin = tmp / "bin"
        mock_bin.mkdir()
        call_log = tmp / "calls.log"

        def write_mock(name: str, body: str) -> None:
            p = mock_bin / name
            p.write_text("#!/bin/sh\n" + body, encoding="utf-8", newline="\n")
            os.chmod(p, 0o755)

        write_mock(
            "apt-get",
            'echo "apt-get $*" >> "${MOCK_LOG}"\n'
            'if [ "${MOCK_FAIL_APT:-0}" = "1" ] && [ "$1" = "install" ]; then exit 42; fi\n'
            'exit 0\n',
        )
        write_mock("curl", 'echo "curl $*" >> "${MOCK_LOG}"\nwhile [ $# -gt 0 ]; do if [ "$1" = "-o" ]; then echo gpg > "$2"; fi; shift; done\nexit 0\n')
        write_mock("dpkg", 'echo "amd64"\n')
        write_mock("systemctl", 'echo "systemctl $*" >> "${MOCK_LOG}"\nexit 0\n')
        write_mock("id", 'exit 0\n')
        write_mock("usermod", 'echo "usermod $*" >> "${MOCK_LOG}"\nexit 0\n')
        write_mock("chown", 'echo "chown $*" >> "${MOCK_LOG}"\nexit 0\n')
        write_mock(
            "docker",
            'echo "docker $*" >> "${MOCK_LOG}"\n'
            'if [ "$1" = "compose" ] && [ "${MOCK_NO_COMPOSE:-0}" = "1" ]; then exit 1; fi\n'
            'if [ "$1" = "network" ] && [ "$2" = "inspect" ] && [ "${MOCK_NET_EXISTS:-0}" = "0" ]; then exit 1; fi\n'
            'exit 0\n',
        )

        # Run inside POSIX sh with paths redirected to sandbox
        def to_posix(p: Path) -> str:
            s = p.resolve().as_posix()
            if len(s) >= 2 and s[1] == ":":
                return f"/{s[0].lower()}{s[2:]}"
            return s

        # Only run local host functional test if not docker-only shell
        local_sh = None
        for cand in [shutil.which("dash"), *find_git_sh_candidates()]:
            if cand and Path(cand).exists():
                local_sh = [cand] if "dash" in cand else [cand, "--posix"]
                break
        if not local_sh:
            print("SKIP: Local host POSIX shell unavailable for filesystem sandbox functional test")
            return

        sb = to_posix(sandbox)
        relocated = (
            script.replace("/etc/apt/", f"{sb}/etc/apt/")
            .replace("/etc/os-release", f"{sb}/etc/os-release")
            .replace("/opt/homecare", f"{sb}/opt/homecare")
        )
        test_sh = tmp / "runcmd_relocated.sh"
        test_sh.write_text(relocated, encoding="utf-8", newline="\n")

        # Scenario A: Fresh install (hide docker initially by putting mock_bin without docker first)
        no_docker_bin = tmp / "bin_nodocker"
        shutil.copytree(mock_bin, no_docker_bin)
        (no_docker_bin / "docker").unlink()
        # Provide a shim docker ONLY after apt-get install runs
        (no_docker_bin / "apt-get").write_text(
            "#!/bin/sh\n"
            'echo "apt-get $*" >> "${MOCK_LOG}"\n'
            'if [ "${MOCK_FAIL_APT:-0}" = "1" ] && [ "$1" = "install" ]; then exit 42; fi\n'
            f'if [ "$1" = "install" ]; then cp "{to_posix(mock_bin / "docker")}" "{to_posix(no_docker_bin / "docker")}"; chmod 755 "{to_posix(no_docker_bin / "docker")}"; fi\n'
            "exit 0\n",
            encoding="utf-8",
            newline="\n",
        )
        os.chmod(no_docker_bin / "apt-get", 0o755)

        # Keep PATH minimal so host /usr/bin/docker (e.g. GitHub Actions ubuntu-latest) is never picked up
        git_root = git_root_dir() if os.name == "nt" else None
        git_usr_bin = (git_root / "usr" / "bin") if git_root else None
        if git_usr_bin and git_usr_bin.exists():
            safe_sys_bin = git_usr_bin
        else:
            safe_sys_bin = tmp / "sys_bin"
            safe_sys_bin.mkdir()
            for tool in ("sh", "dash", "install", "chmod", "mkdir", "cp", "rm"):
                found = shutil.which(tool)
                if found:
                    (safe_sys_bin / tool).symlink_to(found)

        def run_case(bin_dir: Path, extra_env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            call_log.write_text("", encoding="utf-8")
            env = os.environ.copy()
            env["PATH"] = f"{str(bin_dir)}{os.pathsep}{str(safe_sys_bin)}"
            env["MOCK_LOG"] = to_posix(call_log)
            if extra_env:
                env.update(extra_env)
            return subprocess.run(local_sh + [to_posix(test_sh)], env=env, capture_output=True, text=True)

        # Scenario 1: Fresh install
        r1 = run_case(no_docker_bin, {"MOCK_NET_EXISTS": "0"})
        assert r1.returncode == 0, f"Fresh cloud-init run failed: {r1.stderr}"
        log1 = call_log.read_text(encoding="utf-8")
        assert "apt-get install -y docker-ce" in log1
        assert "systemctl enable --now docker" in log1
        assert "docker network create homecare-network" in log1
        assert (sandbox / "opt" / "homecare" / "api" / "releases").is_dir()
        assert (sandbox / "opt" / "homecare" / "ai-agent" / "releases").is_dir()

        # Scenario 2: Repeated idempotent execution
        r2 = run_case(mock_bin, {"MOCK_NET_EXISTS": "1"})
        assert r2.returncode == 0, f"Idempotent repeat failed: {r2.stderr}"
        log2 = call_log.read_text(encoding="utf-8")
        assert "apt-get install" not in log2, "Idempotent repeat should not reinstall Docker"
        assert "docker network create" not in log2, "Idempotent repeat should not recreate homecare-network"

        # Scenario 3: Docker exists but docker compose plugin is missing
        r3 = run_case(mock_bin, {"MOCK_NO_COMPOSE": "1", "MOCK_NET_EXISTS": "1"})
        assert r3.returncode == 0, f"Missing plugin recovery failed: {r3.stderr}"
        log3 = call_log.read_text(encoding="utf-8")
        assert "apt-get install -y docker-buildx-plugin docker-compose-plugin" in log3

        # Scenario 4: Failure propagation (apt-get fails -> non-zero exit)
        (no_docker_bin / "docker").unlink(missing_ok=True)
        r4 = run_case(no_docker_bin, {"MOCK_FAIL_APT": "1"})
        assert r4.returncode == 42, f"Expected exit 42 on apt-get failure, got {r4.returncode}"

        print("PASS: cloud-init functional mocked execution (fresh, idempotent, missing-plugin, failure propagation)")


if __name__ == "__main__":
    test_static_posix_guards()
    test_posix_syntax_and_mocked_execution()
    print("\nALL CLOUD-INIT POSIX REGRESSION TESTS PASSED.")
