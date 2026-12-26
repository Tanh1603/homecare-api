import exec from 'k6/execution'
import http from 'k6/http'
import { check } from 'k6'
import { Counter, Rate } from 'k6/metrics'
import {
  buildBookingSlots,
  nextMeasureBookingSeq,
  nextWarmupBookingSeq,
  plan,
} from './scenarios.mjs'

const name = __ENV.HC_CASE
const target = __ENV.HC_TARGET
const overrides = {
  rate: __ENV.HC_RATE ? Number(__ENV.HC_RATE) : undefined,
  duration: __ENV.HC_DURATION || undefined,
  warmupDuration: __ENV.HC_WARMUP || undefined,
  maxVUs: __ENV.HC_MAX_VUS ? Number(__ENV.HC_MAX_VUS) : undefined,
}
const { url, scenarios, strictSlo, isWrite, minFixtures } = plan(name, target, overrides)
const isMixedRw = ['mixed_rw', 'breakpoint_rw'].includes(name)
const isLegacyWrite = ['booking', 'commerce'].includes(name)
const allowedWriteTargets = ['k8s', 'compose-test']

const rawFixtures = isWrite ? JSON.parse(open(__ENV.HC_FIXTURES || './fixtures.local.json')) : null
if (isWrite) {
  if (__ENV.HC_WRITES !== 'local-only' || !allowedWriteTargets.includes(target)) {
    throw Error('Writes require isolated k8s or compose-test target with HC_WRITES=local-only')
  }
  if (isLegacyWrite && (!Array.isArray(rawFixtures) || rawFixtures.length < minFixtures)) {
    throw Error('Legacy booking/commerce writes require a fixture array entry per VU')
  }
  if (
    isMixedRw &&
    (!rawFixtures ||
      !Array.isArray(rawFixtures.customers) ||
      rawFixtures.customers.length === 0 ||
      !Array.isArray(rawFixtures.services) ||
      rawFixtures.services.length === 0 ||
      !Array.isArray(rawFixtures.products) ||
      rawFixtures.products.length === 0)
  ) {
    throw Error('mixed_rw/breakpoint_rw require prepared fixtures.local.json with customers, services, and products')
  }
}

export const hcReadReqs = new Counter('hc_read_reqs')
export const hcWriteReqs = new Counter('hc_write_reqs')
export const hcBookingAttempts = new Counter('hc_booking_attempts')
export const hcBookingCreated = new Counter('hc_booking_created')
export const hcOrderCreated = new Counter('hc_order_created')
export const hcInfraErrors = new Rate('hc_infra_errors')
export const hcBusinessRejections = new Rate('hc_business_rejections')
export const hcRateLimited = new Rate('hc_rate_limited')
export const hcAuthErrors = new Rate('hc_auth_errors')
export const hcFixtureExhausted = new Counter('hc_fixture_exhausted')

const errorBudget = strictSlo ? 'rate<0.01' : 'rate<0.05'
const checkBudget = strictSlo ? 'rate>0.99' : 'rate>0.95'
const abortOnP95 = name === 'breakpoint' || name === 'breakpoint_rw'

const thresholds = {
  'http_reqs{phase:measure}': ['count>0'],
  'http_req_failed{phase:measure}': [{ threshold: errorBudget, abortOnFail: true, delayAbortEval: '10s' }],
  'http_req_duration{phase:measure}': [
    { threshold: 'p(95)<1000', abortOnFail: abortOnP95, delayAbortEval: '10s' },
  ],
  'checks{phase:measure}': [checkBudget],
  'hc_infra_errors{phase:measure}': [{ threshold: errorBudget, abortOnFail: true, delayAbortEval: '10s' }],
  // Ensure phase:measure sub-metrics are always emitted in --summary-export JSON
  'hc_business_rejections{phase:measure}': ['rate>=0'],
  'hc_rate_limited{phase:measure}': ['rate>=0'],
  'hc_auth_errors{phase:measure}': ['rate>=0'],
  'hc_fixture_exhausted{phase:measure}': ['count>=0'],
  'hc_read_reqs{phase:measure}': ['count>=0'],
  'hc_write_reqs{phase:measure}': ['count>=0'],
  'hc_booking_attempts{phase:measure}': ['count>=0'],
  'hc_booking_created{phase:measure}': ['count>=0'],
  'hc_order_created{phase:measure}': ['count>=0'],
}

export const options = {
  scenarios,
  maxRedirects: 0,
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds,
}

const MIXED_READ_CASES = ['mixed', 'stress', 'soak', 'breakpoint', 'autoscaling']
const RUN_ID = __ENV.HC_RUN || 'local'

const { measure: MEASURE_SLOTS, warmup: WARMUP_SLOTS } = buildBookingSlots(27)

function selectBookingTarget(iter, phase, services) {
  const svcCount = Math.max(1, services.length)
  if (phase === 'warmup') {
    const seq = nextWarmupBookingSeq(iter)
    return {
      svc: services[seq % svcCount],
      slot: WARMUP_SLOTS[Math.floor(seq / svcCount) % WARMUP_SLOTS.length],
    }
  }
  const seq = nextMeasureBookingSeq(iter)
  return {
    svc: services[seq % svcCount],
    slot: MEASURE_SLOTS[Math.floor(seq / svcCount) % MEASURE_SLOTS.length],
  }
}

function recordOutcome(res, phase, kind, op) {
  const tags = { phase, op }
  const status = res.status
  const isInfraErr = status === 0 || status >= 500
  const is429 = status === 429
  const isAuthErr = status === 401 || status === 403
  const isBizReject = status >= 400 && status < 500 && status !== 429 && !isAuthErr

  hcInfraErrors.add(isInfraErr, tags)
  hcRateLimited.add(is429, tags)
  hcAuthErrors.add(isAuthErr, tags)
  hcBusinessRejections.add(isBizReject, tags)

  if (kind === 'read') hcReadReqs.add(1, tags)
  else hcWriteReqs.add(1, tags)
  if (op === 'post_booking') hcBookingAttempts.add(1, tags)

  let bodyOk = false
  if (status >= 200 && status < 300) {
    try {
      bodyOk = res.json('success') === true
    } catch {
      bodyOk = false
    }
  } else if (status === 409) {
    const bodyText = String(res.body || '')
    if (
      bodyText.includes('NO_AVAILABLE_TECHNICIAN') ||
      bodyText.includes('NO_ELIGIBLE_TECHNICIAN') ||
      bodyText.includes('INSUFFICIENT_STOCK') ||
      bodyText.includes('OUT_OF_STOCK')
    ) {
      hcFixtureExhausted.add(1, tags)
    }
  }
  if (bodyOk) {
    if (op === 'post_booking' && status === 201) hcBookingCreated.add(1, tags)
    if (op === 'post_order' && status === 201) hcOrderCreated.add(1, tags)
  }
  return check(res, { success: () => bodyOk }, { phase, op })
}

function executeWarmupMixedRw(iter, cust, services, prod, baseParams) {
  // Representative read + write warmup (60% read, 20% booking, 20% order) using isolated k6-warmup-<RUN_ID> prefix
  // and disjoint WARMUP_SLOTS so JIT/Hikari/gRPC/RabbitMQ write paths warm up without polluting measure reconciliation.
  const bucket = iter % 10
  if (bucket < 2) return recordOutcome(http.get(url + '/service-categories', baseParams), 'warmup', 'read', 'warmup_categories')
  if (bucket < 4) return recordOutcome(http.get(url + '/services', baseParams), 'warmup', 'read', 'warmup_services')
  if (bucket < 6) return recordOutcome(http.get(url + '/products', baseParams), 'warmup', 'read', 'warmup_products')
  if (bucket < 8) {
    const key = `k6-warmup-${RUN_ID}-b-${__VU}-${iter}`
    const { svc, slot } = selectBookingTarget(iter, 'warmup', services)
    const payload = {
      serviceId: svc.id,
      serviceAddressId: cust.addressId,
      preferredStart: slot.preferredStart,
      preferredEnd: slot.preferredEnd,
      notes: `k6-warmup-${RUN_ID}`,
      clientRequestId: key,
    }
    const writeParams = {
      ...baseParams,
      headers: {
        Authorization: 'Bearer ' + cust.token,
        'Content-Type': 'application/json',
        'Idempotency-Key': key,
      },
    }
    return recordOutcome(http.post(url + '/bookings', JSON.stringify(payload), writeParams), 'warmup', 'write', 'post_booking')
  }
  const key = `k6-warmup-${RUN_ID}-o-${__VU}-${iter}`
  const payload = {
    items: [{ productId: prod.id, quantity: 1 }],
    shippingAddressId: cust.addressId,
    paymentMethod: 'COD',
  }
  const writeParams = {
    ...baseParams,
    headers: {
      Authorization: 'Bearer ' + cust.token,
      'Content-Type': 'application/json',
      'Idempotency-Key': key,
    },
  }
  return recordOutcome(http.post(url + '/orders', JSON.stringify(payload), writeParams), 'warmup', 'write', 'post_order')
}

function executeMixedRw(phase) {
  const iter = exec.scenario.iterationInTest
  const customers = rawFixtures.customers
  const services = rawFixtures.services
  const products = rawFixtures.products
  const cust = customers[iter % customers.length]
  const svc = services[iter % services.length]
  const prod = products[iter % products.length]
  const baseParams = { timeout: '8s', tags: { scenario_name: name, phase } }

  if (phase === 'warmup') {
    return executeWarmupMixedRw(iter, cust, services, prod, baseParams)
  }

  const bucket = iter % 100
  if (bucket < 10) {
    return recordOutcome(http.get(url + '/service-categories', baseParams), phase, 'read', 'get_categories')
  }
  if (bucket < 30) {
    const q = bucket % 2 === 0 ? '/services' : '/services?keyword=AC'
    return recordOutcome(http.get(url + q, baseParams), phase, 'read', 'get_services')
  }
  if (bucket < 40) {
    return recordOutcome(http.get(`${url}/services/${svc.id}`, baseParams), phase, 'read', 'get_service_detail')
  }
  if (bucket < 50) {
    return recordOutcome(http.get(url + '/providers', baseParams), phase, 'read', 'get_providers')
  }
  if (bucket < 60) {
    return recordOutcome(http.get(url + '/products', baseParams), phase, 'read', 'get_products')
  }
  if (bucket < 70) {
    return recordOutcome(http.get(`${url}/products/${prod.id}`, baseParams), phase, 'read', 'get_product_detail')
  }
  if (bucket < 75) {
    const authParams = { ...baseParams, headers: { Authorization: 'Bearer ' + cust.token } }
    return recordOutcome(http.get(url + '/bookings?size=10', authParams), phase, 'read', 'get_booking_history')
  }
  if (bucket < 80) {
    const authParams = { ...baseParams, headers: { Authorization: 'Bearer ' + cust.token } }
    return recordOutcome(http.get(url + '/orders?size=10', authParams), phase, 'read', 'get_order_history')
  }
  if (bucket < 95) {
    const key = `k6-measure-${RUN_ID}-b-${__VU}-${iter}`
    const { svc: bookingSvc, slot } = selectBookingTarget(iter, 'measure', services)
    const payload = {
      serviceId: bookingSvc.id,
      serviceAddressId: cust.addressId,
      preferredStart: slot.preferredStart,
      preferredEnd: slot.preferredEnd,
      notes: `k6-measure-${RUN_ID}`,
      clientRequestId: key,
    }
    const writeParams = {
      ...baseParams,
      headers: {
        Authorization: 'Bearer ' + cust.token,
        'Content-Type': 'application/json',
        'Idempotency-Key': key,
      },
    }
    return recordOutcome(http.post(url + '/bookings', JSON.stringify(payload), writeParams), phase, 'write', 'post_booking')
  }

  // 95..99 -> 5% POST /orders (COD only — zero VNPay side-effects)
  const key = `k6-measure-${RUN_ID}-o-${__VU}-${iter}`
  const payload = {
    items: [{ productId: prod.id, quantity: 1 }],
    shippingAddressId: cust.addressId,
    paymentMethod: 'COD',
  }
  const writeParams = {
    ...baseParams,
    headers: {
      Authorization: 'Bearer ' + cust.token,
      'Content-Type': 'application/json',
      'Idempotency-Key': key,
    },
  }
  return recordOutcome(http.post(url + '/orders', JSON.stringify(payload), writeParams), phase, 'write', 'post_order')
}

export default function () {
  const phase = exec.scenario.name === 'warmup' ? 'warmup' : 'measure'
  if (isMixedRw) {
    executeMixedRw(phase)
    return
  }

  const params = { timeout: '8s', tags: { scenario_name: name, phase } }
  if (isLegacyWrite) {
    const f = rawFixtures[(__VU - 1) % rawFixtures.length]
    const body = f?.[name]?.[__ITER]
    if (!body || !f.token) exec.test.abort('Out of local fixtures')
    params.headers = {
      Authorization: 'Bearer ' + f.token,
      'Content-Type': 'application/json',
      'Idempotency-Key': `k6-measure-${RUN_ID}-${name}-${__VU}-${__ITER}`,
    }
    const res = http.post(url + (name === 'booking' ? '/bookings' : '/orders'), JSON.stringify(body), params)
    recordOutcome(res, phase, 'write', name === 'booking' ? 'post_booking' : 'post_order')
    return
  }

  const routes = ['/service-categories', '/services', '/products']
  const path =
    name === 'search'
      ? '/services?keyword=Daikin'
      : MIXED_READ_CASES.includes(name)
        ? routes[exec.scenario.iterationInTest % routes.length]
        : routes[0]
  const res = http.get(url + path, params)
  recordOutcome(res, phase, 'read', 'read_catalog')
}
