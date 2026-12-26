"""Static validation for Docker Compose observability configs, Grafana dashboards, and Kustomize overlays."""

from __future__ import annotations

import json
from pathlib import Path
import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
OBS_DIR = REPO_ROOT / "deploy" / "observability"
K8S_DIR = REPO_ROOT / "deploy" / "kubernetes"


def validate_observability() -> None:
    yaml_files = [
        OBS_DIR / "prometheus" / "prometheus.yml",
        OBS_DIR / "prometheus" / "alerts.yml",
        OBS_DIR / "alertmanager" / "alertmanager.yml",
        OBS_DIR / "loki" / "loki.yaml",
        OBS_DIR / "tempo" / "tempo.yaml",
        OBS_DIR / "grafana" / "provisioning" / "datasources" / "datasources.yml",
        OBS_DIR / "grafana" / "provisioning" / "dashboards" / "dashboards.yml",
    ]
    for path in yaml_files:
        doc = yaml.safe_load(path.read_text(encoding="utf-8"))
        assert isinstance(doc, dict), f"Invalid YAML object: {path}"

    alerts = yaml.safe_load((OBS_DIR / "prometheus" / "alerts.yml").read_text(encoding="utf-8"))
    rules = alerts["groups"][0]["rules"]
    assert len(rules) >= 9, f"Expected >= 9 alert rules, found {len(rules)}"

    alloy_cfg = (OBS_DIR / "alloy" / "config.alloy").read_text(encoding="utf-8")
    assert "otelcol.receiver.otlp" in alloy_cfg
    assert "stage.drop" in alloy_cfg, "Alloy pipeline must redact/drop sensitive log lines"

    dashboards = sorted((OBS_DIR / "grafana" / "dashboards").glob("*.json"))
    assert len(dashboards) == 9, f"Expected 9 Grafana dashboards, found {len(dashboards)}"
    uids: set[str] = set()
    for db in dashboards:
        data = json.loads(db.read_text(encoding="utf-8"))
        assert data.get("uid") and data["uid"] not in uids, f"Missing or duplicate UID in {db.name}"
        uids.add(data["uid"])
        assert data.get("panels"), f"Empty panels in {db.name}"
    print(f"PASS: validated {len(yaml_files)} observability YAMLs, Alloy config, and {len(dashboards)} Grafana dashboards")


def validate_kustomize_overlays() -> None:
    for overlay in ("base", "overlays/local", "overlays/test", "overlays/prod"):
        kust = K8S_DIR / overlay / "kustomization.yaml"
        assert kust.is_file(), f"Missing {kust}"
        doc = yaml.safe_load(kust.read_text(encoding="utf-8"))
        assert doc.get("kind") == "Kustomization", f"Invalid Kustomization kind in {kust}"
        for res in doc.get("resources", []):
            target = (kust.parent / res).resolve()
            assert target.exists(), f"Missing resource '{res}' referenced by {kust}"
    base_kust = (K8S_DIR / "base" / "kustomization.yaml").read_text(encoding="utf-8")
    for required in (
        "MANAGEMENT_SERVER_PORT=9091",
        "MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,prometheus",
        "MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED=true",
        "PROVIDER_URL=http://provider-service:8083",
        "BOOKING_URL=http://booking-service:8084",
        "COMMERCE_URL=http://commerce-service:8085",
        "HOUSEHOLD_URL=http://household-service:8082",
        "PROVIDER_GRPC_ADDRESS=static://provider-service:9083",
    ):
        assert required in base_kust, f"base/kustomization.yaml missing {required}"
    workloads = (K8S_DIR / "base" / "workloads.yaml").read_text(encoding="utf-8")
    assert "sha-000000000000" not in workloads, "Hardcoded fake SHA placeholder must not exist in workloads.yaml"
    print("PASS: validated Kustomize base + local/test/prod overlays + management/DNS config")


def validate_compose_runtime() -> None:
    obs_compose = yaml.safe_load((REPO_ROOT / "compose.observability.yml").read_text(encoding="utf-8"))
    alloy_hc = obs_compose["services"]["alloy"]["healthcheck"]["test"]
    hc_str = " ".join(alloy_hc) if isinstance(alloy_hc, list) else str(alloy_hc)
    assert "wget" not in hc_str, "grafana/alloy image does not ship wget; use bash /dev/tcp readiness probe"
    assert "/-/ready" in hc_str, "alloy healthcheck must probe /-/ready"

    app_compose_text = (REPO_ROOT / "compose.app.yml").read_text(encoding="utf-8")
    app_compose = yaml.safe_load(app_compose_text)
    assert "-XX:+UseSerialGC" not in app_compose_text, (
        "compose.app.yml must not default to UseSerialGC (causes multi-second STW pauses under load/OTel)"
    )
    for svc_name in (
        "household-service",
        "provider-service",
        "booking-service",
        "commerce-service",
        "review-service",
        "notification-service",
        "media-service",
    ):
        mem = str(app_compose["services"][svc_name]["deploy"]["resources"]["limits"]["memory"])
        assert mem.endswith("M") and int(mem[:-1]) >= 768, (
            f"{svc_name} memory limit '{mem}' is too tight for JVM + OpenTelemetry agent (need >= 768M)"
        )
    gw_mem = str(app_compose["services"]["gateway"]["deploy"]["resources"]["limits"]["memory"])
    assert gw_mem.endswith("M") and int(gw_mem[:-1]) >= 640, (
        f"gateway memory limit '{gw_mem}' is too tight for Netty + OTel agent (need >= 640M)"
    )
    disc_mem = str(app_compose["services"]["discovery-service"]["deploy"]["resources"]["limits"]["memory"])
    assert disc_mem.endswith("M") and int(disc_mem[:-1]) >= 512, (
        f"discovery-service memory limit '{disc_mem}' is too tight for Eureka + OTel agent (need >= 512M)"
    )
    print("PASS: validated compose.observability.yml (Alloy healthcheck) and compose.app.yml (memory/GC headroom)")


if __name__ == "__main__":
    validate_observability()
    validate_kustomize_overlays()
    validate_compose_runtime()
    print("\nALL PLATFORM CONFIG VALIDATIONS PASSED.")
