"""Aggregate k6 --summary-export files. Never impute missing samples."""
from pathlib import Path
import csv
import json
import statistics
import sys


def _pick_metric(metrics, base_name):
    tagged = f'{base_name}{{phase:measure}}'
    return metrics.get(tagged) or metrics[base_name]


def _counter_count(metrics, name):
    return int((metrics.get(f'{name}{{phase:measure}}') or metrics.get(name) or {}).get('count', 0))


def _rate_value(metrics, name):
    return float((metrics.get(f'{name}{{phase:measure}}') or metrics.get(name) or {}).get('value', 0.0))


def extract_run(path):
    m = json.loads(Path(path).read_text(encoding='utf-8-sig'))['metrics']
    reqs = _pick_metric(m, 'http_reqs')
    duration = _pick_metric(m, 'http_req_duration')
    failed = _pick_metric(m, 'http_req_failed')
    checks = _pick_metric(m, 'checks')
    dropped = int(m.get('dropped_iterations', {}).get('count', 0))
    if reqs['count'] <= 0:
        raise ValueError('Empty run')
    return {
        'rps': reqs['rate'],
        'reqs': int(reqs['count']),
        'p50_ms': duration['med'],
        'p95_ms': duration['p(95)'],
        'p99_ms': duration['p(99)'],
        'max_ms': duration.get('max', duration['p(99)']),
        'failure_ratio': failed['value'],
        'check_ratio': checks['value'],
        'dropped_iterations': dropped,
        'read_reqs': _counter_count(m, 'hc_read_reqs'),
        'write_reqs': _counter_count(m, 'hc_write_reqs'),
        'bookings_created': _counter_count(m, 'hc_booking_created'),
        'orders_created': _counter_count(m, 'hc_order_created'),
        'infra_error_ratio': _rate_value(m, 'hc_infra_errors'),
        'business_rejection_ratio': _rate_value(m, 'hc_business_rejections'),
        'rate_limited_ratio': _rate_value(m, 'hc_rate_limited'),
    }


def summary(paths):
    if len(paths) < 3 or len({p.resolve() for p in paths}) != len(paths):
        raise ValueError('Need three distinct runs of one scenario')
    rows = []
    for path in paths:
        r = extract_run(path)
        rows.append([
            r['rps'],
            r['p50_ms'],
            r['p95_ms'],
            r['p99_ms'],
            r['failure_ratio'],
            r['check_ratio'],
            r['dropped_iterations'],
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
