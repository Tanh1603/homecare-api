from pathlib import Path
import yaml
root = Path(__file__).parent
docs = [d for f in root.glob('*.yaml') for d in yaml.safe_load_all(f.read_text())]
ids = {(d['kind'], d['metadata'].get('namespace'), d['metadata']['name']) for d in docs}
assert len(ids) == len(docs)
for d in docs:
    if d['kind'] in ('Deployment','StatefulSet'):
        spec = d['spec']
        assert spec['selector']['matchLabels'] == spec['template']['metadata']['labels']
        assert ('Service',d['metadata']['namespace'],d['metadata']['name']) in ids
        assert 'readinessProbe' in spec['template']['spec']['containers'][0]
print(len(ids), 'resources checked')
