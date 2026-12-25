import json
import tempfile
import unittest
from pathlib import Path

from summarize import summary


class SummaryTest(unittest.TestCase):
    def test_rejects_repeated_file(self):
        with self.assertRaises(ValueError):
            summary([Path('same')] * 3)

    def test_median_and_empty_legacy_metrics(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / str(i) for i in range(3)]
            for path, rate in zip(paths, [2, 1, 3]):
                metrics = dict(
                    http_reqs=dict(count=1, rate=rate),
                    http_req_duration={'med': 1, 'p(95)': 2, 'p(99)': 3},
                    http_req_failed=dict(value=0),
                    checks=dict(value=1),
                )
                path.write_text(json.dumps(dict(metrics=metrics)))
            self.assertEqual(summary(paths), [2, 1, 2, 3, 0, 1, 0])
            metrics['http_reqs']['count'] = 0
            paths[0].write_text(json.dumps(dict(metrics=metrics)))
            with self.assertRaises(ValueError):
                summary(paths)

    def test_prefers_measure_phase_and_reports_dropped_iterations(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / f'run-{i}.json' for i in range(3)]
            for path, rate, dropped in zip(paths, [20, 25, 30], [0, 2, 1]):
                metrics = {
                    'http_reqs': {'count': 100, 'rate': 5},
                    'http_reqs{phase:measure}': {'count': 60, 'rate': rate},
                    'http_req_duration': {'med': 50, 'p(95)': 500, 'p(99)': 900},
                    'http_req_duration{phase:measure}': {'med': 10, 'p(95)': 25, 'p(99)': 40},
                    'http_req_failed': {'value': 0.2},
                    'http_req_failed{phase:measure}': {'value': 0.0},
                    'checks': {'value': 0.8},
                    'checks{phase:measure}': {'value': 1.0},
                    'dropped_iterations': {'count': dropped},
                }
                path.write_text(json.dumps({'metrics': metrics}))
            self.assertEqual(summary(paths), [25, 10, 25, 40, 0.0, 1.0, 1])
