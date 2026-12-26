import argparse
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import k8s_scaling as ks


class K8sScalingUnitTests(unittest.TestCase):
    def test_resource_parsers(self):
        self.assertAlmostEqual(ks.parse_k8s_cpu_m("25m"), 25.0)
        self.assertAlmostEqual(ks.parse_k8s_cpu_m("1"), 1000.0)
        self.assertAlmostEqual(ks.parse_k8s_mem_mi("348Mi"), 348.0)
        self.assertAlmostEqual(ks.parse_k8s_mem_mi("1Gi"), 1024.0)
        parsed = ks.parse_docker_stats_line("homecare-backend-test-gateway-1\t15.50%\t320MiB / 640MiB")
        self.assertEqual(parsed, ("homecare-backend-test-gateway-1", 155.0, 320.0))

    def test_prom_parser_prefers_gateway_routes(self):
        prom = (
            'http_server_requests_seconds_count{uri="/actuator/health"} 99\n'
            'spring_cloud_gateway_requests_seconds_count{routeId="provider",status="OK"} 120\n'
            'spring_cloud_gateway_requests_seconds_count{routeId="commerce",status="OK"} 80\n'
        )
        self.assertEqual(ks.parse_gateway_prom_requests(prom), 200.0)

    def test_pod_distribution_ratio(self):
        dist = ks.compute_pod_distribution({"pod-a": 100.0, "pod-b": 50.0}, {"pod-a": 600.0, "pod-b": 450.0})
        self.assertEqual(dist["total_routed_requests"], 900)
        self.assertEqual(dist["per_pod_requests"], {"pod-a": 500, "pod-b": 400})
        self.assertEqual(dist["max_min_ratio"], 1.25)

    def test_extract_k6_metrics_excludes_warmup_from_achieved_rps(self):
        summary = {
            "metrics": {
                "http_reqs{phase:measure}": {"count": 3000, "rate": 22.222},
                "http_req_duration{phase:measure}": {"med": 12.3, "p(95)": 45.6, "p(99)": 88.9, "avg": 18.0, "max": 120.0},
                "http_req_failed{phase:measure}": {"value": 0.002},
                "dropped_iterations": {"count": 4},
            }
        }
        m = ks.extract_k6_metrics(
            summary,
            target_rps=25.0,
            configured_measure_sec=120.0,
            warmup_sec=15.0,
            actual_elapsed_sec=135.2,
        )
        self.assertTrue(m["valid"])
        self.assertEqual(m["achieved_rps"], 25.0)
        self.assertEqual(m["k6_reported_rps"], 22.222)
        self.assertEqual(m["effective_measure_sec"], 120.0)
        self.assertEqual(m["p95_ms"], 45.6)
        self.assertAlmostEqual(m["error_rate_pct"], 0.2)
        self.assertEqual(m["dropped_iterations"], 4)

    def test_extract_k6_metrics_early_termination_uses_observed_measure_duration(self):
        summary = {
            "metrics": {
                "http_reqs{phase:measure}": {"count": 500, "rate": 14.28},
                "http_req_duration{phase:measure}": {"med": 10.0, "p(95)": 50.0, "p(99)": 90.0},
                "http_req_failed{phase:measure}": {"value": 0.0},
            }
        }
        m = ks.extract_k6_metrics(
            summary,
            target_rps=25.0,
            configured_measure_sec=120.0,
            warmup_sec=15.0,
            actual_elapsed_sec=35.0,  # 20s effective measure
        )
        self.assertTrue(m["valid"])
        self.assertEqual(m["effective_measure_sec"], 20.0)
        self.assertEqual(m["achieved_rps"], 25.0)

    def test_missing_summary_and_zero_requests_are_rejected_not_zeroed(self):
        missing = ks.extract_k6_metrics(None, target_rps=25.0)
        self.assertFalse(missing["valid"])
        self.assertEqual(missing["status"], "EXECUTION_ERROR")
        self.assertIsNone(missing["p95_ms"])
        self.assertIsNone(missing["achieved_rps"])

        zero = ks.extract_k6_metrics(
            {
                "metrics": {
                    "http_reqs{phase:measure}": {"count": 0, "rate": 0.0},
                    "http_req_duration{phase:measure}": {"med": 0.0, "p(95)": 0.0, "p(99)": 0.0},
                    "http_req_failed{phase:measure}": {"value": 0.0},
                }
            },
            target_rps=25.0,
            configured_measure_sec=120.0,
        )
        self.assertFalse(zero["valid"])
        self.assertEqual(zero["status"], "FAILED")
        self.assertIsNone(zero["achieved_rps"])

    def test_summarize_runs_excludes_invalid_runs_from_median(self):
        runs = [
            {"valid": True, "k6": {"achieved_rps": 25.0, "k6_reported_rps": 22.2, "p50_ms": 10.0, "p95_ms": 300.0, "p99_ms": 400.0, "error_rate_pct": 0.0, "dropped_iterations": 0}, "resources": {"gateway_per_pod_avg_cpu_m": 80.0}},
            {"valid": True, "k6": {"achieved_rps": 25.0, "k6_reported_rps": 22.2, "p50_ms": 12.0, "p95_ms": 500.0, "p99_ms": 600.0, "error_rate_pct": 0.0, "dropped_iterations": 0}, "resources": {"gateway_per_pod_avg_cpu_m": 100.0}},
            {"valid": False, "k6": {"achieved_rps": None, "k6_reported_rps": None, "p50_ms": None, "p95_ms": None, "p99_ms": None, "error_rate_pct": None, "dropped_iterations": None}, "resources": {}},
        ]
        med = ks.summarize_runs(runs, requested_runs=3)
        self.assertEqual(med["requested_runs"], 3)
        self.assertEqual(med["completed_runs"], 3)
        self.assertEqual(med["valid_runs"], 2)
        self.assertEqual(med["p95_ms_median"], 400.0)
        self.assertEqual(med["gateway_per_pod_avg_cpu_m_median"], 90.0)

    def test_empty_compose_resource_samples_rejected(self):
        with self.assertRaises(RuntimeError):
            ks.validate_compose_resource_samples([])
        with self.assertRaises(RuntimeError):
            ks.validate_compose_resource_samples([{"homecare-backend-test-booking-service-1": {"cpu_m": 10.0, "mem_mi": 300.0}}])
        # Valid sample passes
        ks.validate_compose_resource_samples([{"homecare-backend-test-gateway-1": {"cpu_m": 50.0, "mem_mi": 350.0}}])

    def test_parse_recovery_csv_failure_span(self):
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "run-1.csv"
            p.write_text(
                "metric_name,timestamp,metric_value,extra_tags\n"
                "http_req_failed,1000,0,phase=measure\n"
                "http_req_failed,1010,1,phase=measure\n"
                "http_req_failed,1020,0,phase=measure\n"
                "http_req_failed,1030,1,phase=measure\n"
                "http_req_failed,1035,1,phase=warmup\n",
                encoding="utf-8",
            )
            stats = ks.parse_recovery_csv(p)
            self.assertEqual(stats["total_measure_reqs"], 4)
            self.assertEqual(stats["failed_requests"], 2)
            self.assertEqual(stats["availability_pct"], 50.0)
            self.assertEqual(stats["failure_span_sec"], 21.0)

    def test_cmd_fixed_propagates_nonzero_k6_exit_code_and_preserves_report(self):
        with tempfile.TemporaryDirectory() as td:
            args = argparse.Namespace(target="k8s", replicas=1, scenario="mixed", rate=25, duration=None, max_vus=None, runs=1, out=td)
            fake_run = {
                "run": 1,
                "exit_code": 99,
                "valid": False,
                "classification": {"status": "THRESHOLD_FAILED"},
                "resource_error": None,
                "log_file": str(Path(td) / "run-1.log"),
                "k6": ks.extract_k6_metrics(None, target_rps=25.0),
                "resources": {"sample_count": 0},
                "distribution": None,
            }
            with mock.patch.object(ks, "_scale_k8s_gateway"), mock.patch.object(ks, "_run_k6_with_sampling", return_value=fake_run):
                rc = ks.cmd_fixed(args)
            self.assertEqual(rc, 1)
            report = json.loads((Path(td) / "result.json").read_text(encoding="utf-8"))
            self.assertEqual(report["overall_status"], "FAILED")
            self.assertEqual(report["median"]["valid_runs"], 0)

    def test_cmd_hpa_excludes_cooldown_and_fails_when_no_scale_up(self):
        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td)
            args = argparse.Namespace(scenario="autoscaling", rate=50, duration="5s", max_vus=50, max_cooldown=1, out=td)

            def fake_subprocess_run(cmd, **kwargs):
                (out_dir / "run-1.json").write_text(
                    json.dumps({
                        "metrics": {
                            "http_reqs{phase:measure}": {"count": 250, "rate": 50.0},
                            "http_req_duration{phase:measure}": {"med": 10.0, "p(95)": 25.0, "p(99)": 40.0},
                            "http_req_failed{phase:measure}": {"value": 0.0},
                            "checks{phase:measure}": {"value": 1.0},
                        }
                    }),
                    encoding="utf-8",
                )
                return mock.Mock(returncode=0)

            with (
                mock.patch.object(ks, "_scale_k8s_gateway"),
                mock.patch.object(ks, "_kctl"),
                mock.patch.object(ks, "scrape_gateway_prom_counts", return_value={"gateway-service-a": 10.0}),
                mock.patch.object(ks, "_read_hpa_state", return_value={"current_replicas": 1, "desired_replicas": 1, "cpu_utilization_pct": 20}),
                mock.patch.object(ks, "sample_k8s_resources", return_value={"gateway-service-a": {"cpu_m": 40.0, "mem_mi": 350.0}}),
                mock.patch.object(ks, "list_gateway_pods", return_value=["gateway-service-a"]),
                mock.patch.object(ks.subprocess, "run", side_effect=fake_subprocess_run),
                mock.patch.object(ks.time, "sleep"),
            ):
                rc = ks.cmd_hpa(args)
            self.assertEqual(rc, 1)
            report = json.loads((out_dir / "result.json").read_text(encoding="utf-8"))
            self.assertEqual(report["hpa_status"], "NO_SCALE_UP_OBSERVED")
            self.assertFalse(report["scaled_up"])


if __name__ == "__main__":
    unittest.main()
