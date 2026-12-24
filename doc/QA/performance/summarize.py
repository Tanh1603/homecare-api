"""Aggregate k6 --summary-export files. Never impute missing samples."""
from pathlib import Path
import csv
import json
import statistics
import sys


def summary(paths):
    if len(paths) < 3 or len({p.resolve() for p in paths}) != len(paths):
        raise ValueError('Need three distinct runs of one scenario')
    rows=[]
    for path in paths:
        m=json.loads(path.read_text(encoding='utf-8-sig'))['metrics']
        duration=m['http_req_duration']
        if m['http_reqs']['count'] <= 0:
            raise ValueError('Empty run')
        rows.append([m['http_reqs']['rate'], duration['med'], duration['p(95)'],
                     duration['p(99)'], m['http_req_failed']['value'], m['checks']['value']])
    return [statistics.median(values) for values in zip(*rows)]


if __name__=='__main__':
    output=csv.writer(sys.stdout)
    output.writerow(['configuration','scenario','rps','p50_ms','p95_ms','p99_ms','failure_ratio','check_ratio'])
    output.writerow([sys.argv[1],sys.argv[2],*summary([Path(p) for p in sys.argv[3:]])])
