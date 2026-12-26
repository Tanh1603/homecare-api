import argparse
import io
import json
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

import bench


def _safe_compose_test_meta():
    labels = {"com.docker.compose.project": bench.APPROVED_COMPOSE_APP_PROJECT}
    meta = {
        "homecare-backend-test-gateway-1": {
            "labels": labels,
            "env": {
                "HOMECARE_ENV": "test",
                "SUPABASE_JWKS_URI": "http://e2e-jwks:8090/auth/v1/.well-known/jwks.json",
                "REDIS_URL": "redis://redis:6379/1",
                "HOMECARE_QUOTA_ENABLED": "false",
            },
        }
    }
    for cname, dbname in bench.COMPOSE_TEST_SERVICE_DBS.items():
        env = {
            "HOMECARE_ENV": "test",
            "REDIS_URL": "redis://redis:6379/1",
            "RABBITMQ_URL": "amqp://homecare_test:pw@rabbitmq:5672/test",
            "SPRING_DATASOURCE_URL": f"jdbc:postgresql://postgres:5432/{dbname}?sslmode=disable",
            "SUPABASE_JWKS_URI": "http://e2e-jwks:8090/auth/v1/.well-known/jwks.json",
        }
        if cname.endswith("-notification-service-1"):
            env["FCM_CREDENTIALS_JSON"] = ""
            env["FCM_CREDENTIALS_PATH"] = ""
        if cname.endswith("-commerce-service-1"):
            env["VNPAY_REFUND_ENABLED"] = "false"
            env["COMMERCE_COD_ENABLED"] = "true"
        meta[cname] = {"labels": labels, "env": env}
    return meta


def _write_k6_summary(path: Path, *, p95: float = 250.0, bookings: int = 45, orders: int = 15, slo_ok: bool = True):
    path.write_text(
        json.dumps({
            "metrics": {
                "http_reqs{phase:measure}": {"count": 301, "rate": 10.0, "thresholds": {"count>0": True}},
                "http_req_duration{phase:measure}": {
                    "med": 25.0,
                    "p(95)": p95,
                    "p(99)": p95 * 1.5,
                    "max": p95 * 1.8,
                    "thresholds": {"p(95)<1000": slo_ok},
                },
                "http_req_failed{phase:measure}": {"value": 0.0, "thresholds": {"rate<0.01": True}},
                "checks{phase:measure}": {"value": 1.0, "thresholds": {"rate>0.99": True}},
                "dropped_iterations": {"count": 0},
                "hc_read_reqs{phase:measure}": {"count": 241},
                "hc_write_reqs{phase:measure}": {"count": bookings + orders},
                "hc_booking_created{phase:measure}": {"count": bookings},
                "hc_order_created{phase:measure}": {"count": orders},
                "hc_infra_errors{phase:measure}": {"value": 0.0, "thresholds": {"rate<0.01": True}},
                "hc_business_rejections{phase:measure}": {"value": 0.0},
                "hc_rate_limited{phase:measure}": {"value": 0.0},
            }
        }),
        encoding="utf-8",
    )


class BenchRegressionTests(unittest.TestCase):
    # 1. k6 exits non-zero but produces a valid summary
    def test_01_k6_nonzero_exit_with_valid_summary_fails_run_and_preserves_report(self):
        with tempfile.TemporaryDirectory() as td:
            fake_perf = Path(td)
            (fake_perf / "reports").mkdir()

            def fake_run(cmd, **kwargs):
                for i, tok in enumerate(cmd):
                    if tok == "--summary-export":
                        out_name = Path(cmd[i + 1]).name
                        out_dir = next((fake_perf / "reports").iterdir())
                        _write_k6_summary(out_dir / out_name, p95=2190.23, slo_ok=False)
                return subprocess.CompletedProcess(cmd, 99, "", "")

            args = argparse.Namespace(
                scenario="mixed_rw",
                target="compose-test",
                runs=1,
                rate=10,
                duration="30s",
                warmup="10s",
                reset_between_runs=False,
                allow_quota=False,
                runner="docker",
                k6_image=bench.PINNED_K6_IMAGE,
            )
            stdout_buf, stderr_buf = io.StringIO(), io.StringIO()
            with (
                mock.patch.object(bench, "PERF_DIR", fake_perf),
                mock.patch.object(bench, "cmd_preflight", return_value=0),
                mock.patch.object(bench, "_detect_k6_version", return_value="k6 v2.4.0"),
                mock.patch.object(bench, "_run", side_effect=fake_run),
                mock.patch.object(bench, "run_integrity_checks", return_value={"passed": True, "expected": {"bookings": 45, "orders": 15}, "persisted": {"bookings": 45, "orders": 15}, "violations": {}, "reconciliation_errors": []}),
                mock.patch.object(bench, "_collect_prom_snapshot", return_value={}),
                redirect_stdout(stdout_buf),
                redirect_stderr(stderr_buf),
            ):
                rc = bench.cmd_run(args)
            self.assertEqual(rc, 99)
            self.assertNotIn("PASS: benchmark complete", stdout_buf.getvalue())
            out_dir = next((fake_perf / "reports").iterdir())
            bundle = json.loads((out_dir / "summary.json").read_text(encoding="utf-8"))
            self.assertFalse(bundle["overallPassed"])
            self.assertFalse(bundle["allSloPassed"])
            self.assertTrue(bundle["allHttpSuccess"])
            self.assertEqual(bundle["runs"][0]["status"], "THRESHOLD_FAILED")

    # 2. k6 threshold violation produces failed SLO status; breakpoint treated separately
    def test_02_threshold_violation_vs_breakpoint_classification(self):
        m = {"failure_ratio": 0.0, "infra_error_ratio": 0.0}
        normal = bench.classify_k6_run("mixed_rw", 99, m)
        self.assertEqual(normal["status"], "THRESHOLD_FAILED")
        self.assertFalse(normal["slo_passed"])
        self.assertTrue(normal["http_success"])
        self.assertFalse(normal["exit_ok"])

        bp = bench.classify_k6_run("breakpoint_rw", 99, m)
        self.assertEqual(bp["status"], "BREAKPOINT_REACHED")
        self.assertFalse(bp["slo_passed"])
        self.assertTrue(bp["exit_ok"])

        crash = bench.classify_k6_run("breakpoint_rw", 1, m)
        self.assertEqual(crash["status"], "EXECUTION_ERROR")
        self.assertFalse(crash["exit_ok"])

    # 3. Database reports zero rows despite successful writes
    def test_03_integrity_fails_when_db_reports_zero_rows(self):
        # 6 violation queries return "0", persisted bookings="0", persisted orders="0"
        with (
            mock.patch.object(bench, "_verify_test_pg_identity"),
            mock.patch.object(bench, "_psql_scalar", side_effect=["0", "0", "0", "0", "0", "0", "0", "0"]),
        ):
            res = bench.run_integrity_checks("postgres-test", "postgres_test", run_id="r1", expected_bookings=45, expected_orders=15)
        self.assertFalse(res["passed"])
        self.assertEqual(len(res["reconciliation_errors"]), 2)

    # 4. Persisted booking count differs from expected count
    def test_04_integrity_fails_when_booking_count_differs(self):
        with (
            mock.patch.object(bench, "_verify_test_pg_identity"),
            mock.patch.object(bench, "_psql_scalar", side_effect=["0", "0", "0", "0", "0", "0", "44", "15"]),
        ):
            res = bench.run_integrity_checks("postgres-test", "postgres_test", run_id="r1", expected_bookings=45, expected_orders=15)
        self.assertFalse(res["passed"])
        self.assertTrue(any("Booking count mismatch" in e for e in res["reconciliation_errors"]))

    # 5. Persisted order count differs from expected count (and missing expected counts fail)
    def test_05_integrity_fails_when_order_count_differs_or_missing(self):
        with (
            mock.patch.object(bench, "_verify_test_pg_identity"),
            mock.patch.object(bench, "_psql_scalar", side_effect=["0", "0", "0", "0", "0", "0", "45", "10"]),
        ):
            res = bench.run_integrity_checks("postgres-test", "postgres_test", run_id="r1", expected_bookings=45, expected_orders=15)
        self.assertFalse(res["passed"])
        self.assertTrue(any("Order count mismatch" in e for e in res["reconciliation_errors"]))

        with (
            mock.patch.object(bench, "_verify_test_pg_identity"),
            mock.patch.object(bench, "_psql_scalar", side_effect=["0", "0", "0", "0", "0", "0", "45", "15"]),
        ):
            res_missing = bench.run_integrity_checks("postgres-test", "postgres_test", run_id="r1", expected_bookings=None, expected_orders=None)
        self.assertFalse(res_missing["passed"])
        self.assertTrue(any("Missing expected" in e for e in res_missing["reconciliation_errors"]))

    # 6. Redis reset fails
    def test_06_redis_reset_failure_fails_perform_reset(self):
        def fake_run(cmd, **kwargs):
            if "redis-cli" in cmd:
                return subprocess.CompletedProcess(cmd, 1, "", "connection refused")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with (
            mock.patch.object(bench, "_cleanup_db"),
            mock.patch.object(bench, "_psql_scalar", side_effect=["0", "0", "0"]),
            mock.patch.object(bench, "_run", side_effect=fake_run),
        ):
            res = bench.perform_reset(stock=100000)
        self.assertFalse(res["passed"])
        self.assertTrue(any("Redis FLUSHDB failed" in e for e in res["errors"]))

    # 7. RabbitMQ reset fails
    def test_07_rabbitmq_reset_failure_fails_perform_reset(self):
        def fake_run(cmd, **kwargs):
            if "rabbitmqctl" in cmd:
                return subprocess.CompletedProcess(cmd, 1, "", "vhost error")
            if "DBSIZE" in cmd:
                return subprocess.CompletedProcess(cmd, 0, "(integer) 0", "")
            return subprocess.CompletedProcess(cmd, 0, "OK", "")

        with (
            mock.patch.object(bench, "_cleanup_db"),
            mock.patch.object(bench, "_psql_scalar", side_effect=["0", "0", "0"]),
            mock.patch.object(bench, "_run", side_effect=fake_run),
        ):
            res = bench.perform_reset(stock=100000)
        self.assertFalse(res["passed"])
        self.assertTrue(any("RabbitMQ" in e for e in res["errors"]))

    # 8. Database reset fails
    def test_08_database_reset_failure_fails_perform_reset(self):
        def fake_run(cmd, **kwargs):
            if "DBSIZE" in cmd:
                return subprocess.CompletedProcess(cmd, 0, "0", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with (
            mock.patch.object(bench, "_cleanup_db", side_effect=RuntimeError("psql error")),
            mock.patch.object(bench, "_run", side_effect=fake_run),
        ):
            res = bench.perform_reset(stock=100000)
        self.assertFalse(res["passed"])
        self.assertTrue(any("PostgreSQL reset failed" in e for e in res["errors"]))

    # 9. Database URL includes query parameters
    def test_09_jdbc_url_with_query_parameters(self):
        host, db = bench.parse_jdbc_url("jdbc:postgresql://postgres:5432/booking_test?sslmode=disable&reWriteBatchedInserts=true")
        self.assertEqual((host, db), ("postgres", "booking_test"))

        meta = _safe_compose_test_meta()
        self.assertEqual(bench.validate_compose_test_runtime(meta, allow_writes=True, require_quota_disabled=True), [])

        meta["homecare-backend-test-booking-service-1"]["env"]["SPRING_DATASOURCE_URL"] = "jdbc:postgresql://postgres:5432/booking_db?sslmode=disable"
        errs = bench.validate_compose_test_runtime(meta, allow_writes=True)
        self.assertTrue(any("booking_db" in e and "booking_test" in e for e in errs))

    # 10. Non-approved remote database hostname rejected (Compose + K8s)
    def test_10_non_approved_remote_db_hostname_rejected(self):
        meta = _safe_compose_test_meta()
        meta["homecare-backend-test-commerce-service-1"]["env"]["SPRING_DATASOURCE_URL"] = "jdbc:postgresql://db.corp.internal:5432/commerce_test"
        errs = bench.validate_compose_test_runtime(meta, allow_writes=True)
        self.assertTrue(any("db.corp.internal" in e for e in errs))

        k8s_payload = {
            "items": [
                {"metadata": {"name": "gateway-service", "namespace": "homecare"}, "spec": {"template": {"spec": {"containers": [{"env": [{"name": "SUPABASE_JWKS_URI", "value": "http://auth:8090/jwks"}]}]}}}},
                {"metadata": {"name": "booking-service", "namespace": "homecare"}, "spec": {"template": {"spec": {"containers": [{"env": [{"name": "DB_URL", "value": "jdbc:postgresql://remote.example.com:5432/booking_test?sslmode=require"}]}]}}}},
                {"metadata": {"name": "commerce-service", "namespace": "homecare"}, "spec": {"template": {"spec": {"containers": [{"env": [{"name": "DB_URL", "value": "jdbc:postgresql://postgres:5432/commerce_test"}]}]}}}},
            ]
        }
        k8s_errs = bench.validate_k8s_deployments(k8s_payload, allow_writes=True)
        self.assertTrue(any("remote.example.com" in e for e in k8s_errs))

    # 11. Missing required runtime configuration rejected (fail-closed)
    def test_11_missing_required_runtime_configuration_rejected(self):
        meta = _safe_compose_test_meta()
        del meta["homecare-backend-test-media-service-1"]
        del meta["homecare-backend-test-booking-service-1"]["env"]["SPRING_DATASOURCE_URL"]
        meta["homecare-backend-test-gateway-1"]["labels"] = {"com.docker.compose.project": "homecare-backend-dev"}
        errs = bench.validate_compose_test_runtime(meta, allow_writes=True)
        joined = "\n".join(errs)
        self.assertIn("Missing required container 'homecare-backend-test-media-service-1'", joined)
        self.assertIn("missing required SPRING_DATASOURCE_URL/DB_URL", joined)
        self.assertIn("homecare-backend-dev", joined)

    # 12. Multiple runs preserve independent integrity results
    def test_12_multiple_runs_preserve_independent_integrity_results(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            records = []
            for idx, (p95, b_cnt, o_cnt, slo_ok) in enumerate([(2190.0, 45, 15, False), (640.0, 44, 14, True), (430.0, 46, 16, True)], 1):
                p = root / f"run-{idx}.json"
                _write_k6_summary(p, p95=p95, bookings=b_cnt, orders=o_cnt, slo_ok=slo_ok)
                m = bench.extract_run(p)
                verdict = bench.classify_k6_run("mixed_rw", 0 if slo_ok else 99, m)
                records.append({
                    "run": idx,
                    "run_id": f"batch-r{idx}",
                    "exit_code": 0 if slo_ok else 99,
                    **verdict,
                    "metrics": m,
                    "thresholds": m["thresholds"],
                    "integrity": {"passed": True, "run_id": f"batch-r{idx}", "expected": {"bookings": b_cnt, "orders": o_cnt}, "persisted": {"bookings": b_cnt, "orders": o_cnt}, "violations": {}, "reconciliation_errors": []},
                    "reset": {"passed": True},
                })
            bundle = bench.build_report_bundle(root / "out", scenario="mixed_rw", target="compose-test", run_records=records, k6_version="k6 v2.4.0")
            self.assertEqual(len(bundle["runs"]), 3)
            self.assertEqual([r["integrity"]["persisted"]["bookings"] for r in bundle["runs"]], [45, 44, 46])
            self.assertEqual([r["slo_passed"] for r in bundle["runs"]], [False, True, True])
            self.assertFalse(bundle["overallPassed"])
            self.assertTrue(bundle["allIntegrityPassed"])
            for fname in ("summary.json", "summary.csv", "report.md", "report.html"):
                self.assertTrue((root / "out" / fname).is_file())

    # 13. Docker and native runner configuration parity + pinned k6 image
    def test_13_docker_and_native_runner_parity_and_pinned_image(self):
        self.assertNotIn(":latest", bench.PINNED_K6_IMAGE)
        env_vars = {
            "HC_CASE": "mixed_rw",
            "HC_TARGET": "compose-test",
            "HC_RUN": "abc-r1",
            "HC_WRITES": "local-only",
            "HC_RATE": "10",
            "HC_DURATION": "30s",
            "HC_WARMUP": "10s",
        }
        out_dir = Path("/tmp/k6-parity-test")
        d_cmd, d_env = bench.build_k6_command(runner="docker", k6_image=bench.PINNED_K6_IMAGE, out_dir=out_dir, run_index=1, env_vars=env_vars)
        n_cmd, n_env = bench.build_k6_command(runner="native", k6_image=bench.PINNED_K6_IMAGE, out_dir=out_dir, run_index=1, env_vars=env_vars)
        self.assertIsNone(d_env)
        self.assertIsNotNone(n_env)
        self.assertIn(bench.PINNED_K6_IMAGE, d_cmd)
        for k, v in env_vars.items():
            self.assertIn(f"{k}={v}", d_cmd)
            self.assertEqual(n_env[k], v)
