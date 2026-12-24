"""Opt-in route overlays derived from the checked-in gateway configuration."""
import json
from pathlib import Path
import yaml

GATEWAY = Path(__file__).resolve().parents[2]/'services/gateway-service/src/main/resources/application.yml'


def gateway_overrides():
    routes = yaml.safe_load(GATEWAY.read_text(encoding='utf-8'))['spring']['cloud']['gateway']['server']['webflux']['routes']
    for route in routes:
        name = route['id']
        if not name.endswith('-service-route') or name in ('ai-service-route','commerce-service-route'):
            continue
        route['metadata'] = {'connect-timeout': 2000, 'response-timeout': 8000}
        route.setdefault('filters', []).append({
            'name': 'CircuitBreaker',
            'args': {'name': name, 'statusCodes': ['500','502','503','504']},
        })
    return json.dumps({
        'spring.cloud.gateway.server.webflux.routes': routes,
        'resilience4j.circuitbreaker.configs.default': {
            'slidingWindowSize': 20, 'minimumNumberOfCalls': 10,
            'failureRateThreshold': 50, 'waitDurationInOpenState': '30s',
            'permittedNumberOfCallsInHalfOpenState': 3,
        },
        'resilience4j.timelimiter.configs.default.timeoutDuration': '10s',
    })
