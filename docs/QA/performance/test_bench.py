import json
import tempfile
import unittest
from pathlib import Path

from bench import build_report_bundle, validate_env_map


def _safe_test_envs():
    return {
        "homecare-backend-test-gateway-1": {
            "HOMECARE_ENV": "test",
            "SUPABASE_JWKS_URI": "http://e2e-jwks:8090/auth/v1/.well-known/jwks.json",
            "HOMECARE_QUOTA_ENABLED": "false",
        },
        "homecare-backend-test-booking-service-1": {
            "HOMECARE_ENV": "test",
            "SPRING_DATASOURCE_URL": "jdbc:postgresql://postgres:5432/booking_test",
        },
        "homecare-backend-test-commerce-service-1": {
            "HOMECARE_ENV": "test",
            "SPRING_DATASOURCE_URL": "jdbc:postgresql://postgres:5432/commerce_test",
            "VNPAY_REFUND_ENABLED": "false",
            "COMMERCE_COD_ENABLED": "true",
        },
        "homecare-backend-test-notification-service-1": {
            "HOMECARE_ENV": "test",
            "FCM_CREDENTIALS_JSON": "",
            "FCM_CREDENTIALS_PATH": "",
        },
    }


class BenchPreflightAndReportTest(unittest.TestCase):
    def test_valid_isolated_test_env_passes(self):
        errors = validate_env_map(_safe_test_envs(), allow_writes=True, require_quota_disabled=True)
        self.assertEqual(errors, [])

    def test_rejects_dev_env_cloud_db_live_fcm_and_quota(self):
        envs = _safe_test_envs()
        envs["homecare-backend-test-gateway-1"]["HOMECARE_ENV"] = "dev"
        envs["homecare-backend-test-gateway-1"]["SUPABASE_JWKS_URI"] = "https://abc.supabase.co/auth/v1/jwks"
        envs["homecare-backend-test-gateway-1"]["HOMECARE_QUOTA_ENABLED"] = "true"
        envs["homecare-backend-test-booking-service-1"]["SPRING_DATASOURCE_URL"] = "jdbc:postgresql://ep.neon.tech/booking_db"
        envs["homecare-backend-test-commerce-service-1"]["VNPAY_REFUND_ENABLED"] = "true"
        envs["homecare-backend-test-notification-service-1"]["FCM_CREDENTIALS_JSON"] = '{"project_id":"prod"}'

        errors = validate_env_map(envs, allow_writes=True, require_quota_disabled=True)
        joined = "\n".join(errors)
        self.assertIn("HOMECARE_ENV='dev'", joined)
        self.assertIn("neon.tech", joined)
        self.assertIn("FCM_CREDENTIALS_JSON", joined)
        self.assertIn("SUPABASE_JWKS_URI", joined)
        self.assertIn("VNPAY_REFUND_ENABLED", joined)
        self.assertIn("HOMECARE_QUOTA_ENABLED=true", joined)

    def test_build_report_bundle_emits_all_four_formats(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            run_files = []
            for idx, (rps, p95, bookings, orders) in enumerate([(20.0, 40.0, 90, 30), (25.0, 50.0, 110, 35), (22.0, 45.0, 100, 32)], 1):
                p = root / f"run-{idx}.json"
                p.write_text(
                    json.dumps({
                        "metrics": {
                            "http_reqs{phase:measure}": {"count": 1000, "rate": rps},
                            "http_req_duration{phase:measure}": {"med": 15.0, "p(95)": p95, "p(99)": 90.0, "max": 200.0},
                            "http_req_failed{phase:measure}": {"value": 0.0},
                            "checks{phase:measure}": {"value": 1.0},
                            "dropped_iterations": {"count": 0},
                            "hc_read_reqs{phase:measure}": {"count": 800},
                            "hc_write_reqs{phase:measure}": {"count": 200},
                            "hc_booking_created{phase:measure}": {"count": bookings},
                            "hc_order_created{phase:measure}": {"count": orders},
                            "hc_infra_errors{phase:measure}": {"value": 0.0},
                            "hc_business_rejections{phase:measure}": {"value": 0.0},
                            "hc_rate_limited{phase:measure}": {"value": 0.0},
                        }
                    }),
                    encoding="utf-8",
                )
                run_files.append(p)

            out_dir = root / "bundle"
            bundle = build_report_bundle(
                out_dir,
                scenario="mixed_rw",
                target="compose-test",
                run_files=run_files,
                integrity={"passed": True, "violations": {"negative_inventory": 0}},
            )
            self.assertEqual(bundle["median"]["rps"], 22.0)
            self.assertEqual(bundle["median"]["p95_ms"], 45.0)
            self.assertEqual(bundle["median"]["bookings_created"], 100.0)
            self.assertEqual(bundle["median"]["orders_created"], 32.0)
            for fname in ("summary.json", "summary.csv", "report.md", "report.html"):
                self.assertTrue((out_dir / fname).is_file(), f"Missing {fname}")
