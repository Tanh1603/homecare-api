import exec from 'k6/execution'
import http from 'k6/http'
import {check, sleep} from 'k6'
import {plan} from './scenarios.mjs'
const name = __ENV.HC_CASE
const {url, stages} = plan(name, __ENV.HC_TARGET)
const write = ['booking','commerce'].includes(name)
const fixtures = write ? JSON.parse(open('./fixtures.local.json')) : []
if (write && (__ENV.HC_WRITES !== 'local-only' || __ENV.HC_TARGET !== 'k8s' || fixtures.length < stages[0].target))
  throw Error('Writes require isolated k8s and a fixture per VU')
export const options = {
  stages, maxRedirects: 0,
  summaryTrendStats: ['avg','med','p(95)','p(99)','max'],
  thresholds: {
    http_req_failed: [{threshold: 'rate<0.05', abortOnFail: true, delayAbortEval: '10s'}],
    http_req_duration: ['p(95)<1000'], checks: ['rate>0.99'],
  },
}
export default function () {
  const params = {timeout:'8s', tags:{scenario_name:name}}
  let res
  if (write) {
    const f = fixtures[__VU-1]
    const body = f?.[name]?.[__ITER]
    if (!body || !f.token) exec.test.abort('Out of local fixtures')
    params.headers = {Authorization:'Bearer '+f.token, 'Content-Type':'application/json',
      'Idempotency-Key':__ENV.HC_RUN+'-'+name+'-'+__VU+'-'+__ITER}
    res = http.post(url+(name==='booking'?'/bookings':'/orders'),JSON.stringify(body),params)
  } else {
    const routes = ['/service-categories','/services','/products']
    const path = name==='search' ? '/services?keyword=Daikin' :
      ['mixed','stress','soak'].includes(name) ? routes[__ITER%3] : routes[0]
    res = http.get(url+path,params)
  }
  check(res, {success:r=>{
    try { return r.status>=200 && r.status<300 && r.json('success')===true }
    catch { return false }
  }})
  sleep(1)
}
