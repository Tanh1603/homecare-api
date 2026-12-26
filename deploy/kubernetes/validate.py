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
from render import render
items=list(render('lab-test'))
assert len([d for d in items if d['kind']=='Deployment'])==8
assert all(isinstance(v,str) for v in items[0]['data'].values())
assert 'azure.com' not in str(items)
for obj in items[1:]:
    if obj['kind']=='Deployment':
        c=obj['spec']['template']['spec']['containers'][0]
        assert all(p in c for p in ['startupProbe','readinessProbe','livenessProbe'])
        assert c['resources']['requests']['cpu']
import json
obs = list(yaml.safe_load_all((root/'observability/resources.yaml').read_text()))
dashboards = [json.loads(next(iter(o['data'].values()))) for o in obs if o['kind']=='ConfigMap']
assert len(dashboards) == 6 and all(x['panels'] for x in dashboards)
assert all(c['spec']['template']['spec']['containers'][0]['ports'][0]['name']=='management'
           for c in items if c['kind']=='Deployment')
pools = {x['metadata']['name']:int(e['value']) for x in items if x['kind']=='Deployment'
         for e in x['spec']['template']['spec']['containers'][0]['env']
         if e['name']=='SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE'}
assert sum(pools.values())==22
assert sum(size*(3 if name in ('provider-service','booking-service','commerce-service') else 1)
           for name,size in pools.items())==48
sql=(root/'booking-plan.sql').read_text()
assert sql.strip().endswith('ROLLBACK;') and sql.count('EXPLAIN (ANALYZE')==2
from resilience import gateway_overrides
routes=json.loads(gateway_overrides())['spring.cloud.gateway.server.webflux.routes']
protected={r['id'] for r in routes if any(isinstance(f,dict) and f.get('name')=='CircuitBreaker'
                                         for f in r.get('filters',[]))}
assert protected=={n+'-service-route' for n in ['provider','booking','household','notification','review','media']}
assert not any('Retry' in str(r.get('filters')) for r in routes)
for name in ('gateway','booking','commerce','provider'):
    target=name+'-service'
    h=yaml.safe_load((root/'hpa.yaml').read_text().replace('gateway-service',target))
    assert h['metadata']['name']==h['spec']['scaleTargetRef']['name']==target
    assert any(x['kind']=='Deployment' and x['metadata']['name']==target for x in items)
    assert h['spec']['minReplicas']==1 and h['spec']['maxReplicas']==3
telemetry=list(yaml.safe_load_all((root/'observability/config.yaml').read_text()))
assert yaml.safe_load(telemetry[0]['data']['tempo.yaml'])['storage']['trace']['backend']=='local'
assert {x['uid'] for x in yaml.safe_load(telemetry[-1]['data']['lab.yaml'])['datasources']}=={'labtempo','labloki'}
assert 'OTEL_SERVICE_NAME' not in str(items)
issuer = next(d for d in docs if d['kind']=='Deployment' and d['metadata']['name']=='auth')
auth_env = issuer['spec']['template']['spec']['containers'][0]['env']
assert next(e['value'] for e in auth_env if e['name']=='E2E_JWT_ISSUER')==items[0]['data']['SUPABASE_JWT_ISSUER']
assert all(d['spec'].get('type','ClusterIP')=='ClusterIP' for d in docs if d['kind']=='Service')
