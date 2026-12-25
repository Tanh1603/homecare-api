import json
import tempfile
import unittest
from pathlib import Path

from summarize import summary


class SummaryTest(unittest.TestCase):
    def test_rejects_repeated_file(self):
        with self.assertRaises(ValueError):
            summary([Path('same')] * 3)

    def test_median_and_empty(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / str(i) for i in range(3)]
            for path, rate in zip(paths, [2, 1, 3]):
                metrics = dict(http_reqs=dict(count=1, rate=rate),
                               http_req_duration={'med':1,'p(95)':2,'p(99)':3},
                               http_req_failed=dict(value=0), checks=dict(value=1))
                path.write_text(json.dumps(dict(metrics=metrics)))
            self.assertEqual(summary(paths), [2,1,2,3,0,1])
            metrics['http_reqs']['count'] = 0
            paths[0].write_text(json.dumps(dict(metrics=metrics)))
            with self.assertRaises(ValueError):
                summary(paths)
