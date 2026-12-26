#!/usr/bin/env python3
"""Lean Kubernetes & Docker Compose runtime scaling benchmark orchestrator (S04-S07, S21).

Reuses run.js, scenarios.mjs, and bench.py's pinned grafana/k6:2.4.0 Docker runner.
Collects per-pod CPU/RAM (kubectl top / docker stats) and per-pod routed request counts
(via Kubernetes pod proxy -> /actuator/prometheus) with zero extra cluster infrastructure.
"""

from __future__ import annotations

import argparse
import csv
import json
import re
import statistics
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

PERF_DIR = Path(__file__).resolve().parent
K8S_DIR = PERF_DIR.parents[2] / "deploy" / "kubernetes"
sys.path.insert(0, str(PERF_DIR))
from bench import (  # noqa: E402
    APPROVED_K8S_CONTEXT,
    APPROVED_K8S_NAMESPACE,
    PINNED_K6_IMAGE,
    build_k6_command,
    classify_k6_run,
)
from summarize import extract_run  # noqa: E402

PROM_GATEWAY_RE = re.compile(r"^spring_cloud_gateway_requests_seconds_count\{[^}]*\}\s+([0-9eE.+-]+)$")
PROM_HTTP_RE = re.compile(r'^http_server_requests_seconds_count\{([^}]*)\}\s+([0-9eE.+-]+)$')

# Matches scenarios.mjs defaults (warmup = 15s when warmup: true)
SCENARIO_DEFAULTS: dict[str, dict[str, Any]] = {
    "smoke": {"warmup_sec": 0.0, "measure_sec": 10.0, "rate": 5.0},
    "baseline": {"warmup_sec": 15.0, "measure_sec": 60.0, "rate": 10.0},
    "catalog": {"warmup_sec": 15.0, "measure_sec": 60.0, "rate": 20.0},
    "search": {"warmup_sec": 15.0, "measure_sec": 60.0, "rate": 15.0},
    "load": {"warmup_sec": 15.0, "measure_sec": 120.0, "rate": 30.0},
    "mixed": {"warmup_sec": 15.0, "measure_sec": 120.0, "rate": 25.0},
    "stress": {"warmup_sec": 15.0, "measure_sec": 155.0, "rate": None},
    "spike": {"warmup_sec": 15.0, "measure_sec": 30.0, "rate": None},
    "autoscaling": {"warmup_sec": 15.0, "measure_sec": 335.0, "rate": None},
    "recovery": {"warmup_sec": 15.0, "measure_sec": 180.0, "rate": 10.0},
}


def parse_duration_seconds(raw: str | float | int | None) -> float:
    if raw is None:
        return 0.0
    if isinstance(raw, (int, float)):
        return float(raw)
    total = 0.0
    matched = False
    for val, unit in re.findall(r"(\d+(?:\.\d+)?)(ms|s|m|h)", str(raw).strip()):
        matched = True
        v = float(val)
        total += v / 1000.0 if unit == "ms" else v if unit == "s" else v * 60.0 if unit == "m" else v * 3600.0
    if not matched:
        raise ValueError(f"Invalid duration string: {raw}")
    return total


def resolve_scenario_timing(
    scenario: str,
    *,
    duration_override: str | None = None,
    warmup_override: str | None = None,
    rate_override: int | None = None,
) -> tuple[float, float, float | None]:
    defaults = SCENARIO_DEFAULTS.get(scenario, {"warmup_sec": 15.0, "measure_sec": 120.0, "rate": None})
    warmup_sec = parse_duration_seconds(warmup_override) if warmup_override else float(defaults["warmup_sec"])
    measure_sec = parse_duration_seconds(duration_override) if duration_override else float(defaults["measure_sec"])
    target_rps = float(rate_override) if rate_override is not None else defaults["rate"]
    return warmup_sec, measure_sec, target_rps


def _run(cmd: list[str], *, check: bool = True, timeout: int = 120) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, check=check, capture_output=True, text=True, timeout=timeout)


def _kctl(*args: str, check: bool = True, timeout: int = 60) -> subprocess.CompletedProcess[str]:
    return _run(["kubectl", "--context", APPROVED_K8S_CONTEXT, "-n", APPROVED_K8S_NAMESPACE, *args], check=check, timeout=timeout)


def parse_k8s_cpu_m(raw: str) -> float:
    s = raw.strip()
    if s.endswith("n"):
        return float(s[:-1]) / 1_000_000.0
    if s.endswith("u"):
        return float(s[:-1]) / 1_000.0
    if s.endswith("m"):
        return float(s[:-1])
    return float(s) * 1000.0


def parse_k8s_mem_mi(raw: str) -> float:
    s = raw.strip()
    units = {"Ki": 1 / 1024.0, "Mi": 1.0, "Gi": 1024.0, "Ti": 1024.0 * 1024.0, "K": 1e3 / (1024**2), "M": 1e6 / (1024**2), "G": 1e9 / (1024**2)}
    for suffix, mult in units.items():
        if s.endswith(suffix):
            return float(s[: -len(suffix)]) * mult
    return float(s) / (1024.0 * 1024.0)


def parse_docker_stats_line(line: str) -> tuple[str, float, float] | None:
    parts = [p.strip() for p in line.strip().split("\t")]
    if len(parts) < 3 or not parts[0]:
        return None
    name = parts[0]
    cpu_pct = float(parts[1].rstrip("%"))
    mem_used = parts[2].split("/")[0].strip()
    m = re.match(r"^([0-9.]+)\s*([A-Za-z]+)$", mem_used)
    if not m:
        return None
    val, unit = float(m.group(1)), m.group(2)
    mult = {"B": 1 / (1024**2), "KiB": 1 / 1024.0, "MiB": 1.0, "GiB": 1024.0, "kB": 1e3 / (1024**2), "MB": 1e6 / (1024**2), "GB": 1e9 / (1024**2)}.get(unit, 1.0)
    return name, round(cpu_pct * 10.0, 2), round(val * mult, 2)  # 100% = 1000m


def parse_gateway_prom_requests(prom_text: str) -> float:
    gw_total = 0.0
    gw_found = False
    http_total = 0.0
    for line in prom_text.splitlines():
        if not line or line.startswith("#"):
            continue
        m = PROM_GATEWAY_RE.match(line)
        if m:
            gw_found = True
            gw_total += float(m.group(1))
            continue
        m2 = PROM_HTTP_RE.match(line)
        if m2 and "/actuator" not in m2.group(1):
            http_total += float(m2.group(2))
    return gw_total if gw_found else http_total


def extract_k6_metrics(
    summary: dict[str, Any] | None,
    *,
    target_rps: float | None = None,
    configured_measure_sec: float | None = None,
    warmup_sec: float = 0.0,
    actual_elapsed_sec: float | None = None,
) -> dict[str, Any]:
    if not summary or not isinstance(summary, dict) or not summary.get("metrics"):
        return {
            "valid": False,
            "status": "EXECUTION_ERROR",
            "error": "Missing or empty k6 summary export",
            "target_rps": target_rps,
            "achieved_rps": None,
            "k6_reported_rps": None,
            "effective_measure_sec": None,
            "requests": None,
            "p50_ms": None,
            "p95_ms": None,
            "p99_ms": None,
            "avg_ms": None,
            "max_ms": None,
            "error_rate_pct": None,
            "infra_error_rate_pct": None,
            "rate_limited_pct": None,
            "checks_rate_pct": None,
            "dropped_iterations": None,
        }

    metrics = summary["metrics"]
    dur = metrics.get("http_req_duration{phase:measure}") or metrics.get("http_req_duration")
    reqs = metrics.get("http_reqs{phase:measure}") or metrics.get("http_reqs")
    failed = metrics.get("http_req_failed{phase:measure}") or metrics.get("http_req_failed")
    infra = metrics.get("hc_infra_errors{phase:measure}")
    rl = metrics.get("hc_rate_limited{phase:measure}")
    checks = metrics.get("checks{phase:measure}") or metrics.get("checks")
    dropped = metrics.get("dropped_iterations")

    def _opt(m: dict[str, Any] | None, key: str) -> float | None:
        if not isinstance(m, dict):
            return None
        src = m.get("values", m)
        val = src.get(key)
        return float(val) if val is not None else None

    def _opt_rate(m: dict[str, Any] | None) -> float | None:
        if not isinstance(m, dict):
            return None
        src = m.get("values", m)
        if src.get("rate") is not None:
            return float(src["rate"])
        if src.get("value") is not None:
            return float(src["value"])
        return None

    req_count = _opt(reqs, "count")
    k6_rate = _opt(reqs, "rate")
    p50 = _opt(dur, "med")
    p95 = _opt(dur, "p(95)")
    p99 = _opt(dur, "p(99)")
    avg = _opt(dur, "avg")
    max_ms = _opt(dur, "max")
    fail_rate = _opt_rate(failed)
    infra_rate = _opt_rate(infra)
    rl_rate = _opt_rate(rl)
    chk_rate = _opt_rate(checks)
    dropped_cnt = _opt(dropped, "count")

    missing = [
        name for name, val in (
            ("requests", req_count),
            ("p50_ms", p50),
            ("p95_ms", p95),
            ("p99_ms", p99),
            ("error_rate", fail_rate),
        )
        if val is None
    ]
    if missing:
        return {
            "valid": False,
            "status": "INVALID_RESULT",
            "error": f"Missing required k6 metrics: {', '.join(missing)}",
            "target_rps": target_rps,
            "achieved_rps": None,
            "k6_reported_rps": round(k6_rate, 3) if k6_rate is not None else None,
            "effective_measure_sec": None,
            "requests": int(round(req_count)) if req_count is not None else None,
            "p50_ms": round(p50, 2) if p50 is not None else None,
            "p95_ms": round(p95, 2) if p95 is not None else None,
            "p99_ms": round(p99, 2) if p99 is not None else None,
            "avg_ms": round(avg, 2) if avg is not None else None,
            "max_ms": round(max_ms, 2) if max_ms is not None else None,
            "error_rate_pct": round(fail_rate * 100.0, 4) if fail_rate is not None else None,
            "infra_error_rate_pct": round(infra_rate * 100.0, 4) if infra_rate is not None else None,
            "rate_limited_pct": round(rl_rate * 100.0, 4) if rl_rate is not None else None,
            "checks_rate_pct": round(chk_rate * 100.0, 4) if chk_rate is not None else None,
            "dropped_iterations": int(round(dropped_cnt)) if dropped_cnt is not None else None,
        }

    req_int = int(round(req_count))  # type: ignore[arg-type]
    # Effective measurement duration excludes warm-up and respects early termination
    eff_measure_sec: float | None = configured_measure_sec
    if actual_elapsed_sec is not None:
        observed_measure = max(0.0, actual_elapsed_sec - warmup_sec)
        if configured_measure_sec is not None:
            # Use observed time if k6 aborted early (>2s shorter than configured)
            eff_measure_sec = observed_measure if observed_measure < (configured_measure_sec - 2.0) else configured_measure_sec
        else:
            eff_measure_sec = observed_measure

    achieved_rps = round(req_int / eff_measure_sec, 3) if (eff_measure_sec and eff_measure_sec > 0) else (round(k6_rate, 3) if k6_rate is not None else None)
    valid = req_int > 0
    return {
        "valid": valid,
        "status": "OK" if valid else "FAILED",
        "error": None if valid else "Zero measured requests recorded",
        "target_rps": target_rps,
        "achieved_rps": achieved_rps if valid else None,
        "k6_reported_rps": round(k6_rate, 3) if k6_rate is not None else None,
        "effective_measure_sec": round(eff_measure_sec, 2) if eff_measure_sec is not None else None,
        "requests": req_int,
        "p50_ms": round(p50, 2),  # type: ignore[arg-type]
        "p95_ms": round(p95, 2),  # type: ignore[arg-type]
        "p99_ms": round(p99, 2),  # type: ignore[arg-type]
        "avg_ms": round(avg, 2) if avg is not None else None,
        "max_ms": round(max_ms, 2) if max_ms is not None else None,
        "error_rate_pct": round(fail_rate * 100.0, 4),  # type: ignore[operator]
        "infra_error_rate_pct": round(infra_rate * 100.0, 4) if infra_rate is not None else None,
        "rate_limited_pct": round(rl_rate * 100.0, 4) if rl_rate is not None else None,
        "checks_rate_pct": round(chk_rate * 100.0, 4) if chk_rate is not None else None,
        "dropped_iterations": int(round(dropped_cnt)) if dropped_cnt is not None else 0,
    }


def compute_pod_distribution(before: dict[str, float], after: dict[str, float]) -> dict[str, Any]:
    all_pods = sorted(set(before.keys()) | set(after.keys()))
    deltas: dict[str, int] = {}
    for pod in all_pods:
        delta = max(0, int(round(after.get(pod, 0.0) - before.get(pod, 0.0))))
        deltas[pod] = delta
    total = sum(deltas.values())
    shares = {pod: round((cnt / total * 100.0), 2) if total > 0 else 0.0 for pod, cnt in deltas.items()}
    nonzero = [c for c in deltas.values() if c > 0]
    ratio = round(max(nonzero) / min(nonzero), 2) if len(nonzero) >= 2 else (1.0 if len(nonzero) == 1 else None)
    return {
        "total_routed_requests": total,
        "per_pod_requests": deltas,
        "per_pod_share_pct": shares,
        "max_min_ratio": ratio,
    }


def list_gateway_pods() -> list[str]:
    try:
        proc = _kctl("get", "pods", "-l", "app=gateway-service", "-o", "json", check=False, timeout=20)
    except (subprocess.TimeoutExpired, OSError):
        return []
    if proc.returncode != 0:
        return []
    items = json.loads(proc.stdout).get("items", [])
    return sorted(p["metadata"]["name"] for p in items if p.get("status", {}).get("phase") == "Running")


def scrape_gateway_prom_counts() -> dict[str, float]:
    counts: dict[str, float] = {}
    for pod in list_gateway_pods():
        try:
            proc = _kctl("get", "--raw", f"/api/v1/namespaces/{APPROVED_K8S_NAMESPACE}/pods/{pod}:9091/proxy/actuator/prometheus", check=False, timeout=15)
        except (subprocess.TimeoutExpired, OSError):
            continue
        if proc.returncode == 0 and proc.stdout:
            counts[pod] = parse_gateway_prom_requests(proc.stdout)
    return counts


def sample_k8s_resources() -> dict[str, dict[str, float]]:
    try:
        proc = _kctl("top", "pods", "--no-headers", check=False, timeout=15)
    except (subprocess.TimeoutExpired, OSError):
        return {}
    res: dict[str, dict[str, float]] = {}
    if proc.returncode != 0:
        return res
    for line in proc.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 3:
            res[parts[0]] = {"cpu_m": round(parse_k8s_cpu_m(parts[1]), 2), "mem_mi": round(parse_k8s_mem_mi(parts[2]), 2)}
    return res


def sample_compose_resources(prefix: str = "homecare-backend-test-") -> dict[str, dict[str, float]]:
    try:
        proc = _run(["docker", "stats", "--no-stream", "--format", "{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}"], check=False, timeout=20)
    except (subprocess.TimeoutExpired, OSError):
        return {}
    res: dict[str, dict[str, float]] = {}
    if proc.returncode != 0:
        return res
    for line in proc.stdout.splitlines():
        parsed = parse_docker_stats_line(line)
        if parsed and parsed[0].startswith(prefix):
            res[parsed[0]] = {"cpu_m": parsed[1], "mem_mi": parsed[2]}
    return res


def validate_compose_resource_samples(samples: list[dict[str, dict[str, float]]], gateway_match: str = "-gateway-") -> None:
    if not samples:
        raise RuntimeError("No Compose resource samples collected. Check running containers and Compose project name.")
    has_gw = any(gateway_match in name for snap in samples for name in snap)
    if not has_gw:
        raise RuntimeError(f"No Compose Gateway container matching '{gateway_match}' found in resource samples.")


def aggregate_resource_samples(samples: list[dict[str, dict[str, float]]], gateway_match: str) -> dict[str, Any]:
    if not samples:
        return {"sample_count": 0}
    gw_pod_cpus: list[float] = []
    gw_pod_mems: list[float] = []
    gw_total_cpus: list[float] = []
    gw_total_mems: list[float] = []
    stack_total_cpus: list[float] = []
    stack_total_mems: list[float] = []
    per_pod_series: dict[str, list[tuple[float, float]]] = {}
    for snap in samples:
        gw_c = gw_m = tot_c = tot_m = 0.0
        for name, vals in snap.items():
            c, m = vals["cpu_m"], vals["mem_mi"]
            tot_c += c
            tot_m += m
            if gateway_match in name:
                gw_c += c
                gw_m += m
                gw_pod_cpus.append(c)
                gw_pod_mems.append(m)
                per_pod_series.setdefault(name, []).append((c, m))
        gw_total_cpus.append(gw_c)
        gw_total_mems.append(gw_m)
        stack_total_cpus.append(tot_c)
        stack_total_mems.append(tot_m)
    per_pod_summary = {
        name: {
            "avg_cpu_m": round(statistics.mean(x[0] for x in pts), 1),
            "peak_cpu_m": round(max(x[0] for x in pts), 1),
            "avg_mem_mi": round(statistics.mean(x[1] for x in pts), 1),
            "peak_mem_mi": round(max(x[1] for x in pts), 1),
        }
        for name, pts in sorted(per_pod_series.items())
    }
    return {
        "sample_count": len(samples),
        "gateway_per_pod_avg_cpu_m": round(statistics.mean(gw_pod_cpus), 1) if gw_pod_cpus else None,
        "gateway_per_pod_peak_cpu_m": round(max(gw_pod_cpus), 1) if gw_pod_cpus else None,
        "gateway_per_pod_avg_mem_mi": round(statistics.mean(gw_pod_mems), 1) if gw_pod_mems else None,
        "gateway_per_pod_peak_mem_mi": round(max(gw_pod_mems), 1) if gw_pod_mems else None,
        "gateway_total_avg_cpu_m": round(statistics.mean(gw_total_cpus), 1),
        "gateway_total_peak_cpu_m": round(max(gw_total_cpus), 1),
        "gateway_total_avg_mem_mi": round(statistics.mean(gw_total_mems), 1),
        "stack_total_avg_cpu_m": round(statistics.mean(stack_total_cpus), 1),
        "stack_total_avg_mem_mi": round(statistics.mean(stack_total_mems), 1),
        "per_gateway_pod": per_pod_summary,
    }


def summarize_runs(runs: list[dict[str, Any]], *, requested_runs: int | None = None) -> dict[str, Any]:
    valid_runs = [r for r in runs if r.get("valid")]

    def _med(vals: list[float | None]) -> float | None:
        clean = [v for v in vals if v is not None]
        return round(float(statistics.median(clean)), 3) if clean else None

    return {
        "requested_runs": requested_runs if requested_runs is not None else len(runs),
        "completed_runs": len(runs),
        "valid_runs": len(valid_runs),
        "achieved_rps_median": _med([r["k6"].get("achieved_rps") for r in valid_runs]),
        "k6_reported_rps_median": _med([r["k6"].get("k6_reported_rps") for r in valid_runs]),
        "p50_ms_median": _med([r["k6"].get("p50_ms") for r in valid_runs]),
        "p95_ms_median": _med([r["k6"].get("p95_ms") for r in valid_runs]),
        "p99_ms_median": _med([r["k6"].get("p99_ms") for r in valid_runs]),
        "error_rate_pct_median": _med([r["k6"].get("error_rate_pct") for r in valid_runs]),
        "dropped_iterations_median": _med([r["k6"].get("dropped_iterations") for r in valid_runs]),
        "gateway_per_pod_avg_cpu_m_median": _med([r["resources"].get("gateway_per_pod_avg_cpu_m") for r in valid_runs]),
        "gateway_per_pod_avg_mem_mi_median": _med([r["resources"].get("gateway_per_pod_avg_mem_mi") for r in valid_runs]),
        "gateway_total_avg_cpu_m_median": _med([r["resources"].get("gateway_total_avg_cpu_m") for r in valid_runs]),
        "gateway_total_avg_mem_mi_median": _med([r["resources"].get("gateway_total_avg_mem_mi") for r in valid_runs]),
        "stack_total_avg_cpu_m_median": _med([r["resources"].get("stack_total_avg_cpu_m") for r in valid_runs]),
        "stack_total_avg_mem_mi_median": _med([r["resources"].get("stack_total_avg_mem_mi") for r in valid_runs]),
    }


def _scale_k8s_gateway(replicas: int) -> None:
    _kctl("delete", "hpa", "gateway-service", "--ignore-not-found")
    _kctl("scale", "deployment/gateway-service", f"--replicas={replicas}")
    _kctl("rollout", "status", "deployment/gateway-service", "--timeout=180s", timeout=200)
    deadline = time.time() + 90
    while time.time() < deadline:
        proc = _kctl("get", "pods", "-l", "app=gateway-service", "-o", "json")
        items = json.loads(proc.stdout).get("items", [])
        ready = [p for p in items if p.get("status", {}).get("phase") == "Running" and all(c.get("ready") for c in p.get("status", {}).get("containerStatuses", []))]
        if len(items) == replicas and len(ready) == replicas:
            return
        time.sleep(2)


def _unlink_stale(out_dir: Path, run_index: int) -> None:
    for ext in ("json", "csv", "log"):
        p = out_dir / f"run-{run_index}.{ext}"
        if p.exists():
            p.unlink()


def _safe_extract_run(summary_path: Path) -> dict[str, Any] | None:
    if not summary_path.exists():
        return None
    try:
        return extract_run(summary_path)
    except (ValueError, KeyError, OSError, json.JSONDecodeError):
        return None


def _run_k6_with_sampling(
    *,
    target: str,
    scenario: str,
    out_dir: Path,
    run_index: int,
    rate: int | None,
    duration: str | None,
    max_vus: int | None,
    emit_csv: bool = False,
) -> dict[str, Any]:
    _unlink_stale(out_dir, run_index)
    warmup_sec, configured_measure_sec, target_rps = resolve_scenario_timing(
        scenario, duration_override=duration, rate_override=rate
    )
    env_vars = {"HC_TARGET": target, "HC_CASE": scenario, "HC_WRITES": "disabled", "HC_RUN": f"{target}-{scenario}-{run_index}"}
    if rate is not None:
        env_vars["HC_RATE"] = str(rate)
    if duration:
        env_vars["HC_DURATION"] = duration
    if max_vus is not None:
        env_vars["HC_MAX_VUS"] = str(max_vus)

    cmd, env = build_k6_command(runner="docker", k6_image=PINNED_K6_IMAGE, out_dir=out_dir, run_index=run_index, env_vars=env_vars, emit_csv=emit_csv)
    log_path = out_dir / f"run-{run_index}.log"
    before_prom = scrape_gateway_prom_counts() if target == "k8s" else {}

    samples: list[dict[str, dict[str, float]]] = []
    stop_evt = threading.Event()
    t0 = time.monotonic()

    def _sampler() -> None:
        while not stop_evt.is_set():
            elapsed = time.monotonic() - t0
            snap = sample_k8s_resources() if target == "k8s" else sample_compose_resources("homecare-backend-test-" if target == "compose-test" else "homecare-backend-dev-")
            # Exclude warm-up window from reported load-phase resource averages
            if snap and elapsed >= warmup_sec:
                samples.append(snap)
            stop_evt.wait(5.0)

    t = threading.Thread(target=_sampler, daemon=True)
    t.start()
    rc = 1
    try:
        with log_path.open("w", encoding="utf-8") as log:
            proc = subprocess.run(cmd, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=900)
            rc = proc.returncode
    except subprocess.TimeoutExpired:
        rc = 124
    finally:
        actual_elapsed = time.monotonic() - t0
        stop_evt.set()
        t.join(timeout=10)

    after_prom = scrape_gateway_prom_counts() if target == "k8s" else {}
    summary_path = out_dir / f"run-{run_index}.json"
    summary = json.loads(summary_path.read_text(encoding="utf-8")) if summary_path.exists() else None
    k6_metrics = extract_k6_metrics(
        summary,
        target_rps=target_rps,
        configured_measure_sec=configured_measure_sec,
        warmup_sec=warmup_sec,
        actual_elapsed_sec=actual_elapsed,
    )
    summary_metrics = _safe_extract_run(summary_path)
    verdict = classify_k6_run(scenario=scenario, exit_code=rc, metrics=summary_metrics)

    gw_match = "gateway-service-" if target == "k8s" else "-gateway-"
    resource_error = None
    if target in ("compose", "compose-test"):
        try:
            validate_compose_resource_samples(samples, gw_match)
        except RuntimeError as exc:
            resource_error = str(exc)

    res_summary = aggregate_resource_samples(samples, gw_match)
    dist = compute_pod_distribution(before_prom, after_prom) if target == "k8s" else None
    valid = bool(k6_metrics["valid"]) and resource_error is None
    return {
        "run": run_index,
        "exit_code": rc,
        "valid": valid,
        "classification": verdict,
        "resource_error": resource_error,
        "log_file": str(log_path),
        "k6": k6_metrics,
        "resources": res_summary,
        "distribution": dist,
    }


def cmd_fixed(args: argparse.Namespace) -> int:
    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    if args.target == "k8s":
        _scale_k8s_gateway(args.replicas)

    runs: list[dict[str, Any]] = []
    for i in range(1, args.runs + 1):
        run_obj = _run_k6_with_sampling(
            target=args.target,
            scenario=args.scenario,
            out_dir=out_dir,
            run_index=i,
            rate=args.rate,
            duration=args.duration,
            max_vus=args.max_vus,
        )
        runs.append(run_obj)
        k6_m = run_obj["k6"]
        res_m = run_obj["resources"]
        dist = run_obj["distribution"]
        print(
            f"[run {i}/{args.runs}] rc={run_obj['exit_code']} valid={run_obj['valid']} "
            f"status={run_obj['classification']['status']} rps={k6_m['achieved_rps']} "
            f"(k6={k6_m['k6_reported_rps']}) p50={k6_m['p50_ms']}ms p95={k6_m['p95_ms']}ms "
            f"p99={k6_m['p99_ms']}ms err={k6_m['error_rate_pct']}% drop={k6_m['dropped_iterations']} "
            f"gw_cpu={res_m.get('gateway_per_pod_avg_cpu_m')}m gw_mem={res_m.get('gateway_per_pod_avg_mem_mi')}Mi"
            + (f" s21={dist['per_pod_share_pct']}" if dist else ""),
            flush=True,
        )
        if i < args.runs:
            time.sleep(10)

    summary_stats = summarize_runs(runs, requested_runs=args.runs)
    failed = any(r["exit_code"] != 0 or not r["valid"] for r in runs)
    payload = {
        "mode": "fixed",
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "target": args.target,
        "replicas": args.replicas if args.target == "k8s" else 1,
        "scenario": args.scenario,
        "rate_override": args.rate,
        "duration_override": args.duration,
        "overall_status": "FAILED" if failed else "PASSED",
        "median": summary_stats,
        "runs": runs,
    }
    (out_dir / "result.json").write_text(json.dumps(payload, indent=2), encoding="utf-8")
    print(f"SAVED {out_dir / 'result.json'} overall_status={payload['overall_status']}")
    return 1 if failed else 0


def _read_hpa_state() -> dict[str, Any]:
    try:
        proc = _kctl("get", "hpa", "gateway-service", "-o", "json", check=False, timeout=15)
    except (subprocess.TimeoutExpired, OSError):
        return {}
    if proc.returncode != 0:
        return {}
    obj = json.loads(proc.stdout)
    st = obj.get("status", {})
    cpu_pct = None
    for m in st.get("currentMetrics", []) or []:
        if m.get("type") == "Resource" and m.get("resource", {}).get("name") == "cpu":
            cpu_pct = m["resource"].get("current", {}).get("averageUtilization")
    return {
        "current_replicas": st.get("currentReplicas"),
        "desired_replicas": st.get("desiredReplicas"),
        "cpu_utilization_pct": cpu_pct,
    }


def cmd_hpa(args: argparse.Namespace) -> int:
    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    _unlink_stale(out_dir, 1)
    warmup_sec, configured_measure_sec, target_rps = resolve_scenario_timing(
        args.scenario, duration_override=args.duration, rate_override=args.rate
    )
    _scale_k8s_gateway(1)
    _kctl("apply", "-f", str(K8S_DIR / "hpa.yaml"))
    time.sleep(10)

    before_prom = scrape_gateway_prom_counts()
    peak_prom: dict[str, float] = dict(before_prom)
    timeline: list[dict[str, Any]] = []
    res_samples: list[dict[str, dict[str, float]]] = []
    t0 = time.monotonic()
    load_end_sec: float | None = None
    stop_evt = threading.Event()

    def _poll() -> None:
        while not stop_evt.is_set():
            elapsed = round(time.monotonic() - t0, 1)
            phase = "warmup" if (load_end_sec is None and elapsed < warmup_sec) else ("load" if load_end_sec is None else "cooldown")
            hpa = _read_hpa_state()
            snap = sample_k8s_resources()
            # Exclude warm-up and cooldown from reported load-phase resource averages
            if snap and phase == "load":
                res_samples.append(snap)
            prom = scrape_gateway_prom_counts()
            for p, c in prom.items():
                peak_prom[p] = max(peak_prom.get(p, 0.0), c)
            gw_pods = {k: v for k, v in snap.items() if "gateway-service-" in k}
            entry = {"t_sec": elapsed, "phase": phase, **hpa, "gateway_pods": gw_pods}
            timeline.append(entry)
            print(
                f"[hpa t={elapsed:5.1f}s {phase:8s}] rep={hpa.get('current_replicas')}->{hpa.get('desired_replicas')} "
                f"cpu={hpa.get('cpu_utilization_pct')}% pods={len(gw_pods)}",
                flush=True,
            )
            stop_evt.wait(5.0)

    t = threading.Thread(target=_poll, daemon=True)
    t.start()
    rc = 1
    log_path = out_dir / "run-1.log"
    try:
        env_vars = {"HC_TARGET": "k8s", "HC_CASE": args.scenario, "HC_WRITES": "disabled", "HC_RUN": "k8s-hpa"}
        if args.rate is not None:
            env_vars["HC_RATE"] = str(args.rate)
        if args.duration:
            env_vars["HC_DURATION"] = args.duration
        if args.max_vus is not None:
            env_vars["HC_MAX_VUS"] = str(args.max_vus)
        cmd, env = build_k6_command(runner="docker", k6_image=PINNED_K6_IMAGE, out_dir=out_dir, run_index=1, env_vars=env_vars)
        try:
            with log_path.open("w", encoding="utf-8") as log:
                proc = subprocess.run(cmd, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=900)
                rc = proc.returncode
        except subprocess.TimeoutExpired:
            rc = 124
        load_end_sec = round(time.monotonic() - t0, 1)
        print(f"[hpa] k6 finished at t={load_end_sec}s rc={rc}, waiting for scale-down to 1...", flush=True)

        cooldown_deadline = time.monotonic() + args.max_cooldown
        while time.monotonic() < cooldown_deadline:
            hpa = _read_hpa_state()
            if hpa.get("current_replicas") == 1 and hpa.get("desired_replicas") == 1 and len(list_gateway_pods()) == 1:
                time.sleep(6)
                break
            time.sleep(5)
    finally:
        stop_evt.set()
        t.join(timeout=10)
        _kctl("delete", "hpa", "gateway-service", "--ignore-not-found", check=False)
        _kctl("scale", "deployment/gateway-service", "--replicas=1", check=False)

    transitions: list[dict[str, Any]] = []
    prev_rep = None
    max_observed_replicas = 1
    for row in timeline:
        cur = row.get("current_replicas")
        if cur is not None:
            max_observed_replicas = max(max_observed_replicas, int(cur))
            if cur != prev_rep:
                if prev_rep is not None:
                    transitions.append({"from": prev_rep, "to": cur, "t_sec": row["t_sec"], "phase": row["phase"]})
                prev_rep = cur

    summary_path = out_dir / "run-1.json"
    summary = json.loads(summary_path.read_text(encoding="utf-8")) if summary_path.exists() else None
    k6_m = extract_k6_metrics(
        summary,
        target_rps=target_rps,
        configured_measure_sec=configured_measure_sec,
        warmup_sec=warmup_sec,
        actual_elapsed_sec=load_end_sec,
    )
    summary_metrics = _safe_extract_run(summary_path)
    verdict = classify_k6_run(scenario=args.scenario, exit_code=rc, metrics=summary_metrics)
    scaled_up = max_observed_replicas > 1
    scaled_down = scaled_up and bool(timeline) and timeline[-1].get("current_replicas") == 1
    if not k6_m["valid"]:
        hpa_status = "EXECUTION_ERROR"
    elif not scaled_up:
        hpa_status = "NO_SCALE_UP_OBSERVED"
    elif not scaled_down:
        hpa_status = "SCALE_DOWN_INCOMPLETE"
    elif rc != 0:
        hpa_status = "SCALED_WITH_THRESHOLD_FAILURE"
    else:
        hpa_status = "AUTOSCALING_VERIFIED"

    payload = {
        "mode": "hpa",
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "scenario": args.scenario,
        "rate_override": args.rate,
        "duration_override": args.duration,
        "exit_code": rc,
        "log_file": str(log_path),
        "hpa_status": hpa_status,
        "max_observed_replicas": max_observed_replicas,
        "scaled_up": scaled_up,
        "scaled_down": scaled_down,
        "load_end_sec": load_end_sec,
        "transitions": transitions,
        "classification": verdict,
        "k6": k6_m,
        "resources": aggregate_resource_samples(res_samples, "gateway-service-"),
        "distribution": compute_pod_distribution(before_prom, peak_prom),
        "timeline": timeline,
    }
    (out_dir / "result.json").write_text(json.dumps(payload, indent=2), encoding="utf-8")
    print(f"SAVED {out_dir / 'result.json'} hpa_status={hpa_status} transitions={transitions}")
    return 0 if hpa_status == "AUTOSCALING_VERIFIED" else 1


def parse_recovery_csv(csv_path: Path) -> dict[str, Any]:
    total = 0
    failed = 0
    first_fail_ts: int | None = None
    last_fail_ts: int | None = None
    if not csv_path.exists():
        return {"total_measure_reqs": 0, "failed_requests": 0, "availability_pct": None, "failure_span_sec": 0.0}
    with csv_path.open(encoding="utf-8", newline="") as f:
        reader = csv.DictReader(f)
        for row in reader:
            if row.get("metric_name") != "http_req_failed":
                continue
            extra = row.get("extra_tags", "")
            if "phase=measure" not in extra:
                continue
            total += 1
            val = float(row.get("metric_value", "0") or 0)
            if val > 0:
                failed += 1
                ts = int(row["timestamp"])
                if first_fail_ts is None or ts < first_fail_ts:
                    first_fail_ts = ts
                if last_fail_ts is None or ts > last_fail_ts:
                    last_fail_ts = ts
    failure_span_sec = float(last_fail_ts - first_fail_ts + 1) if first_fail_ts is not None and last_fail_ts is not None else 0.0
    avail = round(((total - failed) / total) * 100.0, 4) if total > 0 else None
    return {
        "total_measure_reqs": total,
        "failed_requests": failed,
        "availability_pct": avail,
        "failure_span_sec": failure_span_sec,
    }


def cmd_recovery(args: argparse.Namespace) -> int:
    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    _unlink_stale(out_dir, 1)
    warmup_sec, configured_measure_sec, target_rps = resolve_scenario_timing(args.scenario)
    _scale_k8s_gateway(args.replicas)

    before_prom = scrape_gateway_prom_counts()
    peak_prom: dict[str, float] = dict(before_prom)
    res_samples: list[dict[str, dict[str, float]]] = []
    stop_evt = threading.Event()
    t0 = time.monotonic()

    def _poll() -> None:
        while not stop_evt.is_set():
            elapsed = time.monotonic() - t0
            snap = sample_k8s_resources()
            if snap and elapsed >= warmup_sec:
                res_samples.append(snap)
            for p, c in scrape_gateway_prom_counts().items():
                peak_prom[p] = max(peak_prom.get(p, 0.0), c)
            stop_evt.wait(5.0)

    env_vars = {"HC_TARGET": "k8s", "HC_CASE": args.scenario, "HC_WRITES": "disabled", "HC_RUN": f"k8s-recovery-r{args.replicas}"}
    cmd, env = build_k6_command(runner="docker", k6_image=PINNED_K6_IMAGE, out_dir=out_dir, run_index=1, env_vars=env_vars, emit_csv=True)
    log_path = out_dir / "run-1.log"

    t = threading.Thread(target=_poll, daemon=True)
    t.start()
    deleted_pod = None
    pod_delete_duration_sec = None
    deployment_recovery_sec = None
    execution_error = None
    rc = 1
    k6_proc: subprocess.Popen[str] | None = None
    try:
        with log_path.open("w", encoding="utf-8") as log:
            k6_proc = subprocess.Popen(cmd, env=env, stdout=log, stderr=subprocess.STDOUT)
            time.sleep(args.delete_after)
            if k6_proc.poll() is not None:
                rc = k6_proc.returncode
                raise RuntimeError(f"k6 exited early with code {rc} before Gateway Pod deletion")
            for p, c in scrape_gateway_prom_counts().items():
                peak_prom[p] = max(peak_prom.get(p, 0.0), c)
            pods = list_gateway_pods()
            if not pods:
                raise RuntimeError("No running gateway pod to delete")
            deleted_pod = pods[0]
            t_del = time.monotonic()
            print(f"[recovery] deleting pod {deleted_pod} at +{args.delete_after}s...", flush=True)
            _kctl("delete", "pod", deleted_pod, "--wait=true", timeout=120)
            pod_delete_duration_sec = round(time.monotonic() - t_del, 2)
            _kctl("rollout", "status", "deployment/gateway-service", "--timeout=300s", timeout=310)
            deployment_recovery_sec = round(time.monotonic() - t_del, 2)
            print(f"[recovery] pod deleted in {pod_delete_duration_sec}s, deployment recovered in {deployment_recovery_sec}s", flush=True)
            rc = k6_proc.wait(timeout=600)
    except Exception as exc:
        execution_error = str(exc)
        if k6_proc is not None and k6_proc.poll() is None:
            k6_proc.terminate()
            try:
                k6_proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                k6_proc.kill()
                k6_proc.wait(timeout=5)
    finally:
        actual_elapsed = time.monotonic() - t0
        stop_evt.set()
        t.join(timeout=10)

    for p, c in scrape_gateway_prom_counts().items():
        peak_prom[p] = max(peak_prom.get(p, 0.0), c)

    summary_path = out_dir / "run-1.json"
    summary = json.loads(summary_path.read_text(encoding="utf-8")) if summary_path.exists() else None
    k6_m = extract_k6_metrics(
        summary,
        target_rps=target_rps,
        configured_measure_sec=configured_measure_sec,
        warmup_sec=warmup_sec,
        actual_elapsed_sec=actual_elapsed,
    )
    summary_metrics = _safe_extract_run(summary_path)
    verdict = classify_k6_run(scenario=args.scenario, exit_code=rc, metrics=summary_metrics)
    csv_stats = parse_recovery_csv(out_dir / "run-1.csv")
    status = "EXECUTION_ERROR" if (execution_error or not k6_m["valid"]) else ("PASSED" if rc == 0 else "THRESHOLD_FAILED")
    payload = {
        "mode": "recovery",
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "replicas": args.replicas,
        "scenario": args.scenario,
        "status": status,
        "execution_error": execution_error,
        "deleted_pod": deleted_pod,
        "pod_delete_duration_sec": pod_delete_duration_sec,
        "deployment_recovery_sec": deployment_recovery_sec,
        "exit_code": rc,
        "log_file": str(log_path),
        "classification": verdict,
        "k6": k6_m,
        "availability": csv_stats,
        "resources": aggregate_resource_samples(res_samples, "gateway-service-"),
        "distribution": compute_pod_distribution(before_prom, peak_prom),
    }
    (out_dir / "result.json").write_text(json.dumps(payload, indent=2), encoding="utf-8")
    print(
        f"SAVED {out_dir / 'result.json'} status={status} delete={pod_delete_duration_sec}s "
        f"deploy_recovery={deployment_recovery_sec}s avail={csv_stats['availability_pct']}% "
        f"failed={csv_stats['failed_requests']} span={csv_stats['failure_span_sec']}s"
    )
    return 0 if status == "PASSED" else 1


def main() -> int:
    parser = argparse.ArgumentParser(description="HomeCare Phase 1 Kubernetes scaling benchmark runner")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_fixed = sub.add_parser("fixed")
    p_fixed.add_argument("--target", choices=["k8s", "compose", "compose-test"], required=True)
    p_fixed.add_argument("--replicas", type=int, default=1)
    p_fixed.add_argument("--scenario", default="mixed")
    p_fixed.add_argument("--rate", type=int, default=None)
    p_fixed.add_argument("--duration", default=None)
    p_fixed.add_argument("--max-vus", type=int, default=None)
    p_fixed.add_argument("--runs", type=int, default=3)
    p_fixed.add_argument("--out", required=True)
    p_fixed.set_defaults(func=cmd_fixed)

    p_hpa = sub.add_parser("hpa")
    p_hpa.add_argument("--scenario", default="autoscaling")
    p_hpa.add_argument("--rate", type=int, default=None)
    p_hpa.add_argument("--duration", default=None)
    p_hpa.add_argument("--max-vus", type=int, default=None)
    p_hpa.add_argument("--max-cooldown", type=int, default=360)
    p_hpa.add_argument("--out", required=True)
    p_hpa.set_defaults(func=cmd_hpa)

    p_rec = sub.add_parser("recovery")
    p_rec.add_argument("--replicas", type=int, default=2)
    p_rec.add_argument("--scenario", default="recovery")
    p_rec.add_argument("--delete-after", type=int, default=45)
    p_rec.add_argument("--out", required=True)
    p_rec.set_defaults(func=cmd_recovery)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
