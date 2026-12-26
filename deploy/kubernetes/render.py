"""Render a local-only Kubernetes List. No credentials in rendered manifests."""
import json
import re
import sys
from pathlib import Path

import yaml
from resilience import gateway_overrides

ROOT = Path(__file__).parent
PORTS = dict(gateway=8080, household=8082, provider=8083, booking=8084,
             commerce=8085, review=8086, notification=8087, media=8088)
GRPC = {'household','provider','booking','commerce','media'}


def resource(kind, name, api='v1', **fields):
    return dict(apiVersion=api, kind=kind, metadata=dict(name=name, namespace='homecare'), **fields)


def probe(group, failures):
    return dict(httpGet=dict(path='/actuator/health/'+group, port=9091),
                periodSeconds=5, timeoutSeconds=3, failureThreshold=failures)


def render(tag):
    if not re.fullmatch(r'[a-z0-9][a-z0-9.-]{0,90}', tag) or tag == 'latest':
        raise ValueError('Use a local build tag or pinned SHA')
    config = yaml.safe_load((ROOT/'local.yaml.in').read_text())
    for key, port in PORTS.items():
        config[key.upper()+'_URL'] = f'http://{key}-service:{port}'
        if key in GRPC:
            config[key.upper()+'_GRPC_ADDRESS'] = f'static://{key}-service:{port+1000}'
    yield resource('ConfigMap','lab',data=config)
    for key, port in PORTS.items():
        name = key+'-service'
        labels = dict(app=name)
        ports = [dict(name='http',port=port)]
        env = dict(SERVER_PORT=str(port))
        if config.get('HC_TRACING') == 'true':
            env.update(JAVA_TOOL_OPTIONS=config['JAVA_TOOL_OPTIONS']+' -javaagent:/opt/otel.jar',
                       OTEL_SERVICE_NAME=name, OTEL_EXPORTER_OTLP_PROTOCOL='grpc',
                       OTEL_EXPORTER_OTLP_ENDPOINT='http://alloy.monitoring:4317',
                       OTEL_METRICS_EXPORTER='none', OTEL_LOGS_EXPORTER='none',
                       LOGGING_STRUCTURED_FORMAT_CONSOLE='logstash')
        if key == 'gateway' and config.get('HC_BREAKERS') == 'true':
            env['SPRING_APPLICATION_JSON'] = gateway_overrides()
        if key != 'gateway':
            env['SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE'] = str(5 if key in ('booking','commerce') else 3 if key in ('provider','household') else 2)
        if key in GRPC:
            env[key.upper()+'_GRPC_PORT'] = str(port+1000)
            ports.append(dict(name='grpc',port=port+1000))
        if key != 'gateway':
            env['DB_URL'] = f'jdbc:postgresql://postgres.homecare-infra:5432/{key}_db'
        yield resource('Service',name,spec=dict(selector=labels,ports=ports))
        container = dict(name=name,image=f'ghcr.io/tanh1603/homecare-{name}:{tag}',
                         imagePullPolicy='IfNotPresent',ports=[dict(name='management',containerPort=9091)],
                         envFrom=[dict(configMapRef=dict(name='lab')),dict(secretRef=dict(name='lab-app'))],
                         env=[dict(name=k,value=v) for k,v in env.items()],
                         startupProbe=probe('liveness',60),readinessProbe=probe('readiness',3),
                         livenessProbe=probe('liveness',6),
                         resources=dict(requests=dict(cpu='200m',memory='384Mi'),
                                        limits=dict(memory='1Gi')))
        spec = dict(automountServiceAccountToken=False,terminationGracePeriodSeconds=45,containers=[container])
        yield resource('Deployment',name,'apps/v1',spec=dict(
            selector=dict(matchLabels=labels),strategy=dict(type='RollingUpdate',
            rollingUpdate=dict(maxSurge=1,maxUnavailable=0)),
            template=dict(metadata=dict(labels=labels),spec=spec)))


if __name__ == '__main__':
    print(json.dumps(dict(apiVersion='v1',kind='List',items=list(render(sys.argv[1])))))
