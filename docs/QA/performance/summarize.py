"""Aggregate k6 --summary-export files. Never impute missing samples."""
from pathlib import Path
import csv
import json
import statistics
import sys


def _pick_metric(metrics, base_name):
    tagged = f'{base_name}{{phase:measure}}'
    if tagged in metrics:
        return metrics[tagged]
    if base_name in metrics:
        return metrics[base_name]
    raise ValueError(f'Missing required metric: {base_name}')


def _optional_counter(metrics, name):
    entry = metrics.get(f'{name}{{phase:measure}}') or metrics.get(name)
    if entry is None or 'count' not in entry:
        return None
    return int(entry['count'])


def _optional_rate(metrics, name):
    entry = metrics.get(f'{name}{{phase:measure}}') or metrics.get(name)
    if entry is None or 'value' not in entry:
        return None
    return float(entry['value'])


def extract_thresholds(metrics):
    """Extract per-threshold pass/fail boolean map (True=passed, False=failed) from k6 summary-export metrics.

    Note: k6 --summary-export encodes plain booleans as 'crossed/failed' (false=passed, true=failed),
    whereas handleSummary() objects encode {'ok': True/False}.
    """
    outcomes = {}
    for metric_name, data in metrics.items():
        if not isinstance(data, dict):
            continue
        th = data.get('thresholds')
        if isinstance(th, dict):
            for expr, val in th.items():
                if isinstance(val, dict):
                    outcomes[f'{metric_name}:{expr}'] = bool(val.get('ok', False))
                else:
                    outcomes[f'{metric_name}:{expr}'] = not bool(val)
    return outcomes


def extract_run(path):
    raw = json.loads(Path(path).read_text(encoding='utf-8-sig'))
    if 'metrics' not in raw or not isinstance(raw['metrics'], dict):
        raise ValueError(f'Invalid k6 summary export (missing metrics): {path}')
    m = raw['metrics']
    reqs = _pick_metric(m, 'http_reqs')
    duration = _pick_metric(m, 'http_req_duration')
    failed = _pick_metric(m, 'http_req_failed')
    checks = _pick_metric(m, 'checks')
    # k6 omits dropped_iterations when zero; keep 0 only when metric absent, never mask required metrics
    dropped = int(m['dropped_iterations']['count']) if 'dropped_iterations' in m and 'count' in m['dropped_iterations'] else 0
    if reqs.get('count', 0) <= 0:
        raise ValueError('Empty run')
    thresholds = extract_thresholds(m)
    return {
        'rps': float(reqs['rate']),
        'reqs': int(reqs['count']),
        'p50_ms': float(duration['med']),
        'p95_ms': float(duration['p(95)']),
        'p99_ms': float(duration['p(99)']),
        'max_ms': float(duration.get('max', duration['p(99)'])),
        'failure_ratio': float(failed['value']),
        'check_ratio': float(checks['value']),
        'dropped_iterations': dropped,
        'read_reqs': _optional_counter(m, 'hc_read_reqs'),
        'write_reqs': _optional_counter(m, 'hc_write_reqs'),
        'booking_attempts': _optional_counter(m, 'hc_booking_attempts'),
        'bookings_created': _optional_counter(m, 'hc_booking_created'),
        'orders_created': _optional_counter(m, 'hc_order_created'),
        'infra_error_ratio': _optional_rate(m, 'hc_infra_errors'),
        'business_rejection_ratio': _optional_rate(m, 'hc_business_rejections'),
        'rate_limited_ratio': _optional_rate(m, 'hc_rate_limited'),
        'auth_error_ratio': _optional_rate(m, 'hc_auth_errors'),
        'fixture_exhausted': _optional_counter(m, 'hc_fixture_exhausted'),
        'thresholds': thresholds,
        'thresholds_ok': all(thresholds.values()) if thresholds else None,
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
