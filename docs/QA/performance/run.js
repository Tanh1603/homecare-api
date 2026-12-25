import exec from 'k6/execution'
import http from 'k6/http'
import { check } from 'k6'
import { plan } from './scenarios.mjs'

const name = __ENV.HC_CASE
const { url, scenarios, strictSlo, minFixtures } = plan(name, __ENV.HC_TARGET)
const write = ['booking', 'commerce'].includes(name)
const fixtures = write ? JSON.parse(open('./fixtures.local.json')) : []
if (write && (__ENV.HC_WRITES !== 'local-only' || __ENV.HC_TARGET !== 'k8s' || fixtures.length < minFixtures)) {
  throw Error('Writes require isolated k8s and a fixture per VU')
}

const errorBudget = strictSlo ? 'rate<0.01' : 'rate<0.05'
const checkBudget = strictSlo ? 'rate>0.99' : 'rate>0.95'

export const options = {
  scenarios,
  maxRedirects: 0,
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_reqs{phase:measure}': ['count>0'],
    'http_req_failed{phase:measure}': [{ threshold: errorBudget, abortOnFail: true, delayAbortEval: '10s' }],
    'http_req_duration{phase:measure}': [
      { threshold: 'p(95)<1000', abortOnFail: name === 'breakpoint', delayAbortEval: '10s' },
    ],
    'checks{phase:measure}': [checkBudget],
  },
}

const MIXED_CASES = ['mixed', 'stress', 'soak', 'breakpoint', 'autoscaling']

export default function () {
  const phase = exec.scenario.name === 'warmup' ? 'warmup' : 'measure'
  const params = { timeout: '8s', tags: { scenario_name: name, phase } }
  let res
  if (write) {
    const f = fixtures[(__VU - 1) % fixtures.length]
    const body = f?.[name]?.[__ITER]
    if (!body || !f.token) exec.test.abort('Out of local fixtures')
    params.headers = {
      Authorization: 'Bearer ' + f.token,
      'Content-Type': 'application/json',
      'Idempotency-Key': __ENV.HC_RUN + '-' + name + '-' + __VU + '-' + __ITER,
    }
    res = http.post(url + (name === 'booking' ? '/bookings' : '/orders'), JSON.stringify(body), params)
  } else {
    const routes = ['/service-categories', '/services', '/products']
    const path =
      name === 'search'
        ? '/services?keyword=Daikin'
        : MIXED_CASES.includes(name)
          ? routes[exec.scenario.iterationInTest % routes.length]
          : routes[0]
    res = http.get(url + path, params)
  }
  check(
    res,
    {
      success: (r) => {
        try {
          return r.status >= 200 && r.status < 300 && r.json('success') === true
        } catch {
          return false
        }
      },
    },
    { phase },
  )
}
