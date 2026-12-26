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
                "http_reqs{phase:measure}": {"count": 301, "rate": 10.0, "thresholds": {"count>0": False}},
                "http_req_duration{phase:measure}": {
                    "med": 25.0,
                    "p(95)": p95,
                    "p(99)": p95 * 1.5,
                    "max": p95 * 1.8,
                    "thresholds": {"p(95)<1000": (not slo_ok)},
                },
                "http_req_failed{phase:measure}": {"value": 0.0, "thresholds": {"rate<0.01": False}},
                "checks{phase:measure}": {"value": 1.0, "thresholds": {"rate>0.99": False}},
                "dropped_iterations": {"count": 0},
                "hc_read_reqs{phase:measure}": {"count": 241},
                "hc_write_reqs{phase:measure}": {"count": bookings + orders},
                "hc_booking_created{phase:measure}": {"count": bookings},
                "hc_order_created{phase:measure}": {"count": orders},
                "hc_infra_errors{phase:measure}": {"value": 0.0, "thresholds": {"rate<0.01": False}},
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
            (fake_perf / "fixtures.local.json").write_text(
                json.dumps({
                    "datasetFingerprint": "abc123",
                    "bookingCapacity": {"eligibleTechnicians": 3, "usableMeasureSlots": 132, "usableWarmupSlots": 30},
                    "dataset": {"stockPerProduct": 100000},
                    "products": [{"id": "p1"}],
                }),
                encoding="utf-8",
            )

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
        m = {
            "failure_ratio": 0.0,
            "infra_error_ratio": 0.0,
            "auth_error_ratio": 0.0,
            "fixture_exhausted": 0,
            "thresholds": {"http_req_duration{phase:measure}:p(95)<1000": False},
        }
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
            mock.patch.object(bench, "validate_reset_infrastructure", return_value=[]),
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
            mock.patch.object(bench, "validate_reset_infrastructure", return_value=[]),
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
            mock.patch.object(bench, "validate_reset_infrastructure", return_value=[]),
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

    # 14. Warm-up booking window uniqueness (iterations 6 and 7 never collide)
    def test_14_warmup_booking_window_uniqueness(self):
        script = (
            "import { buildBookingSlots, nextWarmupBookingSeq } from './scenarios.mjs';"
            "const { warmup } = buildBookingSlots(27);"
            "const picked = [];"
            "for (let i = 0; i < 50; i++) { if (i % 10 === 6 || i % 10 === 7) picked.push(warmup[nextWarmupBookingSeq(i) % warmup.length].preferredStart); }"
            "console.log(JSON.stringify({ count: picked.length, unique: new Set(picked).size, firstTwoDistinct: picked[0] !== picked[1] }));"
        )
        proc = subprocess.run(["node", "--input-type=module", "-e", script], cwd=str(bench.PERF_DIR), capture_output=True, text=True, check=True)
        res = json.loads(proc.stdout.strip())
        self.assertEqual(res["count"], 10)
        self.assertEqual(res["unique"], 10)
        self.assertTrue(res["firstTwoDistinct"])

    # 15. Measurement workload capacity calculation (constant and ramping stages)
    def test_15_measurement_workload_capacity_calculation(self):
        baseline = bench.calculate_workload_demand("mixed_rw", "compose-test", rate=10, duration="30s", warmup="10s", safety_margin=1.25)
        self.assertEqual(baseline["expectedMeasureRequests"], 300)
        self.assertEqual(baseline["expectedMeasureBookings"], 45)
        self.assertEqual(baseline["requiredMeasureBookings"], 57)
        self.assertEqual(baseline["expectedWarmupBookings"], 10)
        self.assertEqual(baseline["requiredWarmupBookings"], 13)

        bp = bench.calculate_workload_demand("breakpoint_rw", "compose-test", safety_margin=1.25)
        self.assertEqual(bp["executor"], "ramping-arrival-rate")
        self.assertEqual(len(bp["stages"]), 16)
        self.assertGreater(bp["expectedMeasureBookings"], 1500)
        self.assertGreater(bp["requiredMeasureBookings"], bp["expectedMeasureBookings"])

    # 16. Default mixed_rw 25 RPS x 120 seconds fixture planning
    def test_16_default_mixed_rw_25rps_120s_fixture_planning(self):
        demand = bench.calculate_workload_demand("mixed_rw", "compose-test")
        self.assertEqual(demand["expectedMeasureRequests"], 3000)
        self.assertEqual(demand["expectedMeasureBookings"], 450)
        self.assertEqual(demand["requiredMeasureBookings"], 563)
        self.assertEqual(demand["expectedMeasureOrders"], 150)
        self.assertEqual(demand["requiredOrders"], 188)

    # 17. Insufficient fixture capacity blocks execution before k6 runs
    def test_17_insufficient_fixture_capacity_blocks_execution(self):
        demand = bench.calculate_workload_demand("mixed_rw", "compose-test")  # needs 563 measure slots
        tiny_fixtures = {
            "datasetFingerprint": "deadbeef",
            "bookingCapacity": {"eligibleTechnicians": 1, "usableMeasureSlots": 44, "usableWarmupSlots": 10},
            "dataset": {"stockPerProduct": 100000},
            "products": [{"id": "p1"}],
        }
        errs = bench.validate_fixture_capacity(tiny_fixtures, demand)
        self.assertTrue(any("FIXTURE_EXHAUSTED" in e for e in errs))

        with tempfile.TemporaryDirectory() as td:
            fpath = Path(td) / "fixtures.json"
            fpath.write_text(json.dumps(tiny_fixtures), encoding="utf-8")
            args = bench.argparse.Namespace(
                scenario="mixed_rw", target="compose-test", runs=1, rate=None, duration=None, warmup=None,
                safety_margin=1.25, fixtures=str(fpath), reset_between_runs=False, allow_quota=False,
                runner="docker", k6_image=bench.PINNED_K6_IMAGE,
            )
            with (
                mock.patch.object(bench, "cmd_preflight", return_value=0),
                mock.patch.object(bench, "_run") as m_run,
            ):
                rc = bench.cmd_run(args)
            self.assertEqual(rc, 1)
            # Only node calculate_workload_demand may run; k6 must never be invoked
            for call in m_run.call_args_list:
                cmd = call.args[0]
                self.assertNotIn("k6", " ".join(cmd))

    # 18. Kubernetes deployments with missing configuration rejected (fail-closed)
    def test_18_k8s_deployments_missing_configuration_rejected(self):
        bare_payload = {
            "items": [
                {"metadata": {"name": "gateway-service", "namespace": "homecare"}},
                {"metadata": {"name": "booking-service", "namespace": "homecare"}},
                {"metadata": {"name": "commerce-service", "namespace": "homecare"}},
            ]
        }
        errs = bench.validate_k8s_deployments(bare_payload, allow_writes=True)
        joined = "\n".join(errs)
        self.assertIn("has no containers defined", joined)
        self.assertIn("missing required deployment 'provider-service'", joined)
        self.assertIn("missing required deployment 'notification-service'", joined)

    # 19. Kubernetes envFrom ConfigMap + Secret configuration verification (no secret leakage)
    def test_19_k8s_envfrom_configmap_and_secret_verification(self):
        import base64
        cm_payload = {
            "items": [{
                "metadata": {"name": "homecare-test-config"},
                "data": {
                    "SUPABASE_JWKS_URI": "http://auth.homecare-infra.svc.cluster.local:8090/.well-known/jwks.json",
                    "REDIS_URL": "redis://redis.homecare-infra.svc.cluster.local:6379/1",
                    "RABBITMQ_URL": "amqp://rabbitmq.homecare-infra.svc.cluster.local:5672/test",
                    "VNPAY_REFUND_ENABLED": "false",
                    "COMMERCE_COD_ENABLED": "true",
                    "HOMECARE_QUOTA_ENABLED": "false",
                },
            }]
        }
        sec_payload = {
            "items": [{
                "metadata": {"name": "homecare-db-secret"},
                "data": {
                    "DB_URL": base64.b64encode(b"jdbc:postgresql://postgres.homecare-infra.svc.cluster.local:5432/homecare_test?sslmode=disable").decode("ascii"),
                },
            }]
        }
        deps = {
            "items": [
                {
                    "metadata": {"name": name, "namespace": "homecare"},
                    "spec": {"template": {"spec": {"containers": [{
                        "name": name,
                        "envFrom": [
                            {"configMapRef": {"name": "homecare-test-config"}},
                            {"secretRef": {"name": "homecare-db-secret"}},
                        ],
                    }]}}},
                }
                for name in bench.K8S_REQUIRED_DEPLOYMENTS
            ]
        }
        self.assertEqual(
            bench.validate_k8s_deployments(deps, configmaps_payload=cm_payload, secrets_payload=sec_payload, allow_writes=True, require_quota_disabled=True),
            [],
        )
        # Missing secret must fail closed
        errs_missing = bench.validate_k8s_deployments(deps, configmaps_payload=cm_payload, secrets_payload={"items": []}, allow_writes=True)
        self.assertTrue(any("referenced Secret 'homecare-db-secret' not found" in e for e in errs_missing))

    # 20. PostgreSQL identity rejection prevents Redis FLUSHDB and RabbitMQ purge
    def test_20_pg_identity_rejection_prevents_redis_flushdb(self):
        executed_cmds: list[list[str]] = []

        def fake_run(cmd, **kwargs):
            executed_cmds.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, "PONG", "")

        with (
            mock.patch.object(bench, "_verify_test_pg_identity", side_effect=RuntimeError("wrong pg project")),
            mock.patch.object(bench, "_verify_test_redis_identity"),
            mock.patch.object(bench, "_verify_test_rabbitmq_identity"),
            mock.patch.object(bench, "_cleanup_db") as m_clean,
            mock.patch.object(bench, "_run", side_effect=fake_run),
        ):
            res = bench.perform_reset(stock=100000)
        self.assertFalse(res["passed"])
        self.assertTrue(res["aborted_before_mutation"])
        m_clean.assert_not_called()
        self.assertEqual(executed_cmds, [])

    # 21. Redis identity rejection prevents PostgreSQL mutation
    def test_21_redis_identity_rejection_prevents_postgres_mutation(self):
        with (
            mock.patch.object(bench, "_verify_test_pg_identity"),
            mock.patch.object(bench, "_verify_test_redis_identity", side_effect=RuntimeError("wrong redis container")),
            mock.patch.object(bench, "_verify_test_rabbitmq_identity"),
            mock.patch.object(bench, "_cleanup_db") as m_clean,
            mock.patch.object(bench, "_run") as m_run,
        ):
            res = bench.perform_reset(stock=100000)
        self.assertFalse(res["passed"])
        self.assertTrue(res["aborted_before_mutation"])
        m_clean.assert_not_called()
        m_run.assert_not_called()

    # 22. RabbitMQ identity rejection prevents all mutation
    def test_22_rabbitmq_identity_rejection_prevents_all_mutation(self):
        with (
            mock.patch.object(bench, "_verify_test_pg_identity"),
            mock.patch.object(bench, "_verify_test_redis_identity"),
            mock.patch.object(bench, "_verify_test_rabbitmq_identity", side_effect=RuntimeError("wrong vhost")),
            mock.patch.object(bench, "_cleanup_db") as m_clean,
            mock.patch.object(bench, "_run") as m_run,
        ):
            res = bench.perform_reset(stock=100000)
        self.assertFalse(res["passed"])
        self.assertTrue(res["aborted_before_mutation"])
        m_clean.assert_not_called()
        m_run.assert_not_called()

    # 23. Unexpected threshold failure is NOT a valid breakpoint
    def test_23_unexpected_threshold_failure_is_not_valid_breakpoint(self):
        # 90% infra failure on breakpoint -> INFRA_FAILED (exit_ok=False), NOT BREAKPOINT_REACHED
        catastrophic_metrics = {
            "failure_ratio": 0.90,
            "infra_error_ratio": 0.90,
            "auth_error_ratio": 0.0,
            "fixture_exhausted": 0,
            "thresholds": {"http_req_failed{phase:measure}:rate<0.05": False},
        }
        v_infra = bench.classify_k6_run("breakpoint_rw", 99, catastrophic_metrics)
        self.assertEqual(v_infra["status"], "INFRA_FAILED")
        self.assertFalse(v_infra["exit_ok"])

        # Auth 401/403 failure -> AUTH_FAILED
        auth_metrics = {
            "failure_ratio": 0.20,
            "infra_error_ratio": 0.0,
            "auth_error_ratio": 0.20,
            "fixture_exhausted": 0,
            "thresholds": {"checks{phase:measure}:rate>0.95": False},
        }
        v_auth = bench.classify_k6_run("breakpoint_rw", 99, auth_metrics)
        self.assertEqual(v_auth["status"], "AUTH_FAILED")
        self.assertFalse(v_auth["exit_ok"])

        # Fixture exhaustion -> FIXTURE_EXHAUSTED
        exhaust_metrics = {
            "failure_ratio": 0.10,
            "infra_error_ratio": 0.0,
            "auth_error_ratio": 0.0,
            "fixture_exhausted": 12,
            "thresholds": {"http_req_failed{phase:measure}:rate<0.05": False},
        }
        v_ex = bench.classify_k6_run("breakpoint_rw", 99, exhaust_metrics)
        self.assertEqual(v_ex["status"], "FIXTURE_EXHAUSTED")
        self.assertFalse(v_ex["exit_ok"])

        # True latency SLO crossing with 0% infra error -> BREAKPOINT_REACHED (exit_ok=True)
        latency_metrics = {
            "failure_ratio": 0.0,
            "infra_error_ratio": 0.0,
            "auth_error_ratio": 0.0,
            "fixture_exhausted": 0,
            "thresholds": {"http_req_duration{phase:measure}:p(95)<1000": False},
        }
        v_bp = bench.classify_k6_run("breakpoint_rw", 99, latency_metrics)
        self.assertEqual(v_bp["status"], "BREAKPOINT_REACHED")
        self.assertTrue(v_bp["exit_ok"])

    # 24. Reset failure before run 2 produces an aborted/failed report across all 4 formats
    def test_24_reset_failure_before_run_2_produces_failed_aborted_report(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            p1 = root / "run-1.json"
            _write_k6_summary(p1, p95=320.0, bookings=45, orders=15, slo_ok=True)
            m1 = bench.extract_run(p1)
            records = [{
                "run": 1,
                "run_id": "b-r1",
                "exit_code": 0,
                **bench.classify_k6_run("mixed_rw", 0, m1),
                "metrics": m1,
                "thresholds": m1["thresholds"],
                "integrity": {"passed": True, "expected": {"bookings": 45, "orders": 15}, "persisted": {"bookings": 45, "orders": 15}},
                "reset": {"passed": True},
            }]
            out = root / "out"
            bundle = bench.build_report_bundle(
                out,
                scenario="mixed_rw",
                target="compose-test",
                run_records=records,
                requested_runs=3,
                aborted=True,
                abort_reason="Reset failed before run-2: Redis FLUSHDB failed",
                failed_reset={"beforeRun": 2, "passed": False, "errors": ["Redis FLUSHDB failed"]},
            )
            self.assertEqual(bundle["requestedRuns"], 3)
            self.assertEqual(bundle["completedRuns"], 1)
            self.assertTrue(bundle["aborted"])
            self.assertEqual(bundle["status"], "ABORTED")
            self.assertFalse(bundle["overallPassed"])
            self.assertIn("ABORTED", (out / "report.md").read_text(encoding="utf-8"))
            self.assertIn("ABORTED", (out / "report.html").read_text(encoding="utf-8"))
            self.assertIn("ABORTED", (out / "summary.csv").read_text(encoding="utf-8"))

    # 25. Successful repeated runs preserve independent results and pass overall
    def test_25_successful_repeated_runs_preserve_independent_results(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            records = []
            for idx, (p95, b_cnt, o_cnt) in enumerate([(310.0, 45, 15), (340.0, 46, 14), (295.0, 44, 16)], 1):
                p = root / f"run-{idx}.json"
                _write_k6_summary(p, p95=p95, bookings=b_cnt, orders=o_cnt, slo_ok=True)
                m = bench.extract_run(p)
                records.append({
                    "run": idx,
                    "run_id": f"ok-r{idx}",
                    "exit_code": 0,
                    **bench.classify_k6_run("mixed_rw", 0, m),
                    "metrics": m,
                    "thresholds": m["thresholds"],
                    "integrity": {"passed": True, "expected": {"bookings": b_cnt, "orders": o_cnt}, "persisted": {"bookings": b_cnt, "orders": o_cnt}},
                    "reset": {"passed": True},
                })
            bundle = bench.build_report_bundle(root / "out", scenario="mixed_rw", target="compose-test", run_records=records, requested_runs=3)
            self.assertEqual(bundle["requestedRuns"], 3)
            self.assertEqual(bundle["completedRuns"], 3)
            self.assertFalse(bundle["aborted"])
            self.assertEqual(bundle["status"], "PASS")
            self.assertTrue(bundle["overallPassed"])
            self.assertEqual([r["metrics"]["p95_ms"] for r in bundle["runs"]], [310.0, 340.0, 295.0])
