import assert from 'node:assert/strict'
import {
  buildBookingSlots,
  estimateScenarioDemand,
  loads,
  nextMeasureBookingSeq,
  nextWarmupBookingSeq,
  plan,
} from './scenarios.mjs'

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

// 1. Warm-up booking window uniqueness (iterations 6 and 7 must NOT collide; 50 warmup reqs -> 10 unique slots)
const slots = buildBookingSlots(27)
assert.equal(slots.measure.length, 44)
assert.equal(slots.warmup.length, 10)
const measureSet = new Set(slots.measure.map((s) => s.preferredStart))
const warmupSet = new Set(slots.warmup.map((s) => s.preferredStart))
for (const ws of warmupSet) {
  assert.equal(measureSet.has(ws), false, 'warmup and measure slots must be disjoint')
}
const warmupSeqs = []
for (let iter = 0; iter < 50; iter++) {
  if (iter % 10 === 6 || iter % 10 === 7) {
    warmupSeqs.push(nextWarmupBookingSeq(iter))
  }
}
assert.deepEqual(warmupSeqs, [0, 1, 2, 3, 4, 5, 6, 7, 8, 9])
assert.equal(new Set(warmupSeqs.map((seq) => slots.warmup[seq % slots.warmup.length].preferredStart)).size, 10)

// Measure booking sequence is strictly monotonic across 100-iter waves
const measureSeqs = []
for (let iter = 0; iter < 200; iter++) {
  if (iter % 100 >= 80 && iter % 100 < 95) {
    measureSeqs.push(nextMeasureBookingSeq(iter))
  }
}
assert.equal(measureSeqs.length, 30)
assert.equal(measureSeqs[0], 0)
assert.equal(measureSeqs[29], 29)

// 2 & 3. Workload capacity calculation (constant-arrival-rate default 25 RPS x 120s + ramping breakpoint_rw)
const defaultMixedDemand = estimateScenarioDemand('mixed_rw', 'compose-test')
assert.equal(defaultMixedDemand.expectedMeasureRequests, 3000)
assert.equal(defaultMixedDemand.expectedMeasureBookings, 450)
assert.equal(defaultMixedDemand.requiredMeasureBookings, 563) // ceil(450 * 1.25)
assert.equal(defaultMixedDemand.expectedWarmupBookings, 15) // 5 RPS * 15s * 0.20
assert.equal(defaultMixedDemand.requiredWarmupBookings, 19) // ceil(15 * 1.25)

const bpDemand = estimateScenarioDemand('breakpoint_rw', 'compose-test')
assert.equal(bpDemand.executor, 'ramping-arrival-rate')
assert.equal(bpDemand.stages.length, 16)
assert.ok(bpDemand.expectedMeasureRequests > 10000)
assert.ok(bpDemand.requiredMeasureBookings > bpDemand.expectedMeasureBookings)
