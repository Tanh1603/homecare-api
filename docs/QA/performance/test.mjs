import assert from 'node:assert/strict'
import { plan, loads } from './scenarios.mjs'

for (const name of Object.keys(loads)) {
  const k8sPlan = plan(name, 'k8s')
  assert.equal(k8sPlan.url, 'http://127.0.0.1:18080/api/v1')
  assert.equal(k8sPlan.scenarios.measure.tags.phase, 'measure')

  const testComposePlan = plan(name, 'compose-test')
  assert.equal(testComposePlan.url, 'http://127.0.0.1:18081/api/v1')

  assert.throws(() => plan(name, 'azure'))
}
assert.throws(() => plan('unknown', 'compose'))

// smoke and legacy write scenarios skip warmup while keeping measure tag
for (const noWarmup of ['smoke', 'booking', 'commerce']) {
  const p = plan(noWarmup, 'k8s')
  assert.equal(p.scenarios.warmup, undefined, `${noWarmup} must not run warmup`)
  assert.equal(p.scenarios.measure.startTime, '0s')
  assert.equal(p.scenarios.measure.tags.phase, 'measure')
}

// mixed_rw and breakpoint_rw are write scenarios with isolated warmup
const mixedRw = plan('mixed_rw', 'compose-test', { rate: 40, duration: '3m', warmupDuration: '20s' })
assert.equal(mixedRw.isWrite, true)
assert.equal(mixedRw.scenarios.warmup.duration, '20s')
assert.equal(mixedRw.scenarios.measure.startTime, '20s')
assert.equal(mixedRw.scenarios.measure.rate, 40)
assert.equal(mixedRw.scenarios.measure.duration, '3m')

const bpRw = plan('breakpoint_rw', 'compose-test')
assert.equal(bpRw.isWrite, true)
assert.equal(bpRw.scenarios.measure.executor, 'ramping-arrival-rate')
assert.equal(bpRw.scenarios.measure.stages.length, 16)
assert.deepEqual(bpRw.scenarios.measure.stages.slice(0, 4), [
  { duration: '5s', target: 10 },
  { duration: '25s', target: 10 },
  { duration: '5s', target: 20 },
  { duration: '25s', target: 20 },
])

// spike preallocates enough VUs to avoid dropped_iterations
const spike = plan('spike', 'compose')
assert.ok(spike.scenarios.measure.preAllocatedVUs >= 80)
