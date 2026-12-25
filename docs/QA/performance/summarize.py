"""Aggregate k6 --summary-export files. Never impute missing samples."""
from pathlib import Path
import csv
import json
import statistics
import sys


def _pick_metric(metrics, base_name):
    tagged = f'{base_name}{{phase:measure}}'
    return metrics.get(tagged) or metrics[base_name]


def summary(paths):
    if len(paths) < 3 or len({p.resolve() for p in paths}) != len(paths):
        raise ValueError('Need three distinct runs of one scenario')
    rows = []
    for path in paths:
        m = json.loads(path.read_text(encoding='utf-8-sig'))['metrics']
        reqs = _pick_metric(m, 'http_reqs')
        duration = _pick_metric(m, 'http_req_duration')
        failed = _pick_metric(m, 'http_req_failed')
        checks = _pick_metric(m, 'checks')
        dropped = m.get('dropped_iterations', {}).get('count', 0)
        if reqs['count'] <= 0:
            raise ValueError('Empty run')
        rows.append([
            reqs['rate'],
            duration['med'],
            duration['p(95)'],
            duration['p(99)'],
            failed['value'],
            checks['value'],
            dropped,
        ])
    return [statistics.median(values) for values in zip(*rows)]


if __name__ == '__main__':
    output = csv.writer(sys.stdout)
    output.writerow([
        'configuration',
        'scenario',
        'rps',
        'p50_ms',
        'p95_ms',
        'p99_ms',
        'failure_ratio',
        'check_ratio',
        'dropped_iterations',
    ])
    output.writerow([sys.argv[1], sys.argv[2], *summary([Path(p) for p in sys.argv[3:]])])
