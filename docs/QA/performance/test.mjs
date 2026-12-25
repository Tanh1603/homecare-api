import assert from 'node:assert/strict'
import { plan, loads } from './scenarios.mjs'

for (const name of Object.keys(loads)) {
  const k8sPlan = plan(name, 'k8s')
  assert.equal(k8sPlan.url, 'http://127.0.0.1:18080/api/v1')
  assert.equal(k8sPlan.scenarios.measure.tags.phase, 'measure')
  assert.throws(() => plan(name, 'azure'))
}
assert.throws(() => plan('unknown', 'compose'))

// smoke and write scenarios skip warmup while keeping measure tag
for (const noWarmup of ['smoke', 'booking', 'commerce']) {
  const p = plan(noWarmup, 'k8s')
  assert.equal(p.scenarios.warmup, undefined, `${noWarmup} must not run warmup`)
  assert.equal(p.scenarios.measure.startTime, '0s')
  assert.equal(p.scenarios.measure.tags.phase, 'measure')
}

// baseline separates warmup from measure
const baseline = plan('baseline', 'compose')
assert.equal(baseline.url, 'http://127.0.0.1:8080/api/v1')
assert.equal(baseline.scenarios.warmup.tags.phase, 'warmup')
assert.equal(baseline.scenarios.measure.startTime, '15s')
assert.equal(baseline.scenarios.measure.executor, 'constant-arrival-rate')
assert.equal(baseline.strictSlo, true)

// breakpoint uses flat step-up plateaus (5s ramp + 25s hold per tier)
const bp = plan('breakpoint', 'compose')
assert.equal(bp.scenarios.measure.executor, 'ramping-arrival-rate')
assert.equal(bp.scenarios.measure.stages.length, 16)
assert.deepEqual(bp.scenarios.measure.stages.slice(0, 4), [
  { duration: '5s', target: 10 },
  { duration: '25s', target: 10 },
  { duration: '5s', target: 20 },
  { duration: '25s', target: 20 },
])

// spike preallocates enough VUs to avoid dropped_iterations
const spike = plan('spike', 'compose')
assert.ok(spike.scenarios.measure.preAllocatedVUs >= 80)
