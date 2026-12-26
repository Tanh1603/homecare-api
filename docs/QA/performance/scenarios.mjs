const DEFAULT_WARMUP_DURATION = '15s'
const BREAKPOINT_TIERS = [10, 20, 30, 40, 50, 60, 80, 100]
const BREAKPOINT_RW_TIERS = [10, 20, 30, 40, 50, 60, 80, 100]

const TARGET_PORTS = {
  compose: 8080,
  'compose-test': 18081,
  k8s: 18080,
}

function buildStepStages(tiers, ramp = '5s', hold = '25s') {
  return tiers.flatMap((rps) => [
    { duration: ramp, target: rps },
    { duration: hold, target: rps },
  ])
}

export const loads = {
  smoke: {
    executor: 'constant-arrival-rate',
    rate: 5,
    duration: '10s',
    preAllocatedVUs: 5,
    maxVUs: 10,
    warmup: false,
    strictSlo: true,
    write: false,
  },
  baseline: {
    executor: 'constant-arrival-rate',
    rate: 10,
    duration: '1m',
    preAllocatedVUs: 10,
    maxVUs: 30,
    warmup: true,
    strictSlo: true,
    write: false,
  },
  catalog: {
    executor: 'constant-arrival-rate',
    rate: 20,
    duration: '1m',
    preAllocatedVUs: 20,
    maxVUs: 50,
    warmup: true,
    strictSlo: true,
    write: false,
  },
  search: {
    executor: 'constant-arrival-rate',
    rate: 15,
    duration: '1m',
    preAllocatedVUs: 15,
    maxVUs: 45,
    warmup: true,
    strictSlo: true,
    write: false,
  },
  load: {
    executor: 'constant-arrival-rate',
    rate: 30,
    duration: '2m',
    preAllocatedVUs: 30,
    maxVUs: 80,
    warmup: true,
    strictSlo: true,
    write: false,
  },
  mixed: {
    executor: 'constant-arrival-rate',
    rate: 25,
    duration: '2m',
    preAllocatedVUs: 25,
    maxVUs: 75,
    warmup: true,
    strictSlo: true,
    write: false,
  },
  mixed_rw: {
    executor: 'constant-arrival-rate',
    rate: 25,
    duration: '2m',
    preAllocatedVUs: 30,
    maxVUs: 100,
    warmup: true,
    strictSlo: true,
    write: true,
  },
  booking: {
    executor: 'constant-arrival-rate',
    rate: 5,
    duration: '30s',
    preAllocatedVUs: 5,
    maxVUs: 5,
    warmup: false,
    strictSlo: true,
    write: true,
  },
  commerce: {
    executor: 'constant-arrival-rate',
    rate: 5,
    duration: '30s',
    preAllocatedVUs: 5,
    maxVUs: 5,
    warmup: false,
    strictSlo: true,
    write: true,
  },
  breakpoint: {
    executor: 'ramping-arrival-rate',
    startRate: 10,
    stages: buildStepStages(BREAKPOINT_TIERS),
    preAllocatedVUs: 40,
    maxVUs: 150,
    warmup: true,
    strictSlo: false,
    write: false,
  },
  breakpoint_rw: {
    executor: 'ramping-arrival-rate',
    startRate: 10,
    stages: buildStepStages(BREAKPOINT_RW_TIERS),
    preAllocatedVUs: 40,
    maxVUs: 150,
    warmup: true,
    strictSlo: false,
    write: true,
  },
  stress: {
    executor: 'ramping-arrival-rate',
    startRate: 10,
    stages: [
      { duration: '20s', target: 60 },
      { duration: '2m', target: 60 },
      { duration: '15s', target: 0 },
    ],
    preAllocatedVUs: 60,
    maxVUs: 150,
    warmup: true,
    strictSlo: false,
    write: false,
  },
  spike: {
    executor: 'ramping-arrival-rate',
    startRate: 5,
    stages: [
      { duration: '5s', target: 80 },
      { duration: '15s', target: 80 },
      { duration: '10s', target: 5 },
    ],
    preAllocatedVUs: 80,
    maxVUs: 120,
    warmup: true,
    strictSlo: false,
    write: false,
  },
  soak: {
    executor: 'constant-arrival-rate',
    rate: 25,
    duration: '30m',
    preAllocatedVUs: 25,
    maxVUs: 75,
    warmup: true,
    strictSlo: true,
    write: false,
  },
  autoscaling: {
    executor: 'ramping-arrival-rate',
    startRate: 10,
    stages: [
      { duration: '20s', target: 50 },
      { duration: '5m', target: 50 },
      { duration: '15s', target: 0 },
    ],
    preAllocatedVUs: 50,
    maxVUs: 120,
    warmup: true,
    strictSlo: false,
    write: false,
  },
  recovery: {
    executor: 'constant-arrival-rate',
    rate: 10,
    duration: '3m',
    preAllocatedVUs: 10,
    maxVUs: 30,
    warmup: true,
    strictSlo: false,
    write: false,
  },
}

export function parseDurationSeconds(raw) {
  if (typeof raw === 'number' && Number.isFinite(raw)) return raw
  const str = String(raw || '').trim()
  if (!str) return 0
  const re = /(\d+(?:\.\d+)?)(ms|s|m|h)/g
  let total = 0
  let matched = false
  let m
  while ((m = re.exec(str)) !== null) {
    matched = true
    const val = Number(m[1])
    const unit = m[2]
    if (unit === 'ms') total += val / 1000
    else if (unit === 's') total += val
    else if (unit === 'm') total += val * 60
    else if (unit === 'h') total += val * 3600
  }
  if (!matched) {
    throw Error(`Invalid duration string: ${raw}`)
  }
  return total
}

export function buildBookingSlots(days = 27, nowDate = new Date()) {
  const slots = []
  const base = Date.UTC(nowDate.getUTCFullYear(), nowDate.getUTCMonth(), nowDate.getUTCDate() + 1, 0, 0, 0)
  for (let d = 0; d < days; d++) {
    for (const offsetMinutes of [90, 390]) { // 01:30-03:30 UTC and 06:30-08:30 UTC
      const startMs = base + d * 86400000 + offsetMinutes * 60000
      slots.push({
        preferredStart: new Date(startMs).toISOString(),
        preferredEnd: new Date(startMs + 120 * 60000).toISOString(),
      })
    }
  }
  return {
    all: slots,
    measure: slots.slice(0, 44),
    warmup: slots.slice(44),
  }
}

export function nextWarmupBookingSeq(iter) {
  // Warmup uses buckets 6 and 7 in every 10-iteration wave -> monotonic 0, 1, 2, 3... with no collisions
  return Math.floor(iter / 10) * 2 + Math.max(0, (iter % 10) - 6)
}

export function nextMeasureBookingSeq(iter) {
  // Measure uses buckets 80..94 (15 bookings) in every 100-iteration wave -> monotonic 0, 1, 2...
  return Math.floor(iter / 100) * 15 + Math.max(0, (iter % 100) - 80)
}

export function estimateScenarioDemand(name, target, overrides = {}, safetyMargin = 1.25) {
  const p = plan(name, target, overrides)
  const measure = p.scenarios.measure
  const warmup = p.scenarios.warmup
  const margin = Number(safetyMargin) > 0 ? Number(safetyMargin) : 1.25

  let measureRequests = 0
  let measureDurationSec = 0
  const stageBreakdown = []

  if (measure.executor === 'constant-arrival-rate') {
    measureDurationSec = parseDurationSeconds(measure.duration)
    measureRequests = Math.ceil(measure.rate * measureDurationSec)
    stageBreakdown.push({
      stage: 1,
      startRate: measure.rate,
      targetRate: measure.rate,
      durationSec: measureDurationSec,
      expectedRequests: measureRequests,
    })
  } else {
    let prevRate = Number(measure.startRate || 0)
    let elapsed = 0
    for (let i = 0; i < (measure.stages || []).length; i++) {
      const st = measure.stages[i]
      const durSec = parseDurationSeconds(st.duration)
      const targetRate = Number(st.target)
      const stageReqs = ((prevRate + targetRate) / 2) * durSec
      measureRequests += stageReqs
      measureDurationSec += durSec
      stageBreakdown.push({
        stage: i + 1,
        startSec: elapsed,
        endSec: elapsed + durSec,
        startRate: prevRate,
        targetRate,
        durationSec: durSec,
        expectedRequests: Math.ceil(stageReqs),
      })
      elapsed += durSec
      prevRate = targetRate
    }
    measureRequests = Math.ceil(measureRequests)
  }

  let warmupRequests = 0
  let warmupDurationSec = 0
  if (warmup) {
    warmupDurationSec = parseDurationSeconds(warmup.duration)
    warmupRequests = Math.ceil(warmup.rate * warmupDurationSec)
  }

  const isMixedRw = name === 'mixed_rw' || name === 'breakpoint_rw'
  const bookingRatio = isMixedRw ? 0.15 : (name === 'booking' ? 1.0 : 0.0)
  const orderRatio = isMixedRw ? 0.05 : (name === 'commerce' ? 1.0 : 0.0)
  const warmupBookingRatio = isMixedRw ? 0.20 : 0.0

  const expectedMeasureBookings = Math.ceil(measureRequests * bookingRatio)
  const expectedMeasureOrders = Math.ceil(measureRequests * orderRatio)
  const expectedWarmupBookings = Math.ceil(warmupRequests * warmupBookingRatio)

  return {
    scenario: name,
    target,
    executor: measure.executor,
    safetyMargin: margin,
    measureDurationSec,
    warmupDurationSec,
    expectedMeasureRequests: measureRequests,
    expectedWarmupRequests: warmupRequests,
    expectedMeasureBookings,
    expectedMeasureOrders,
    expectedWarmupBookings,
    requiredMeasureBookings: Math.ceil(expectedMeasureBookings * margin),
    requiredWarmupBookings: Math.ceil(expectedWarmupBookings * margin),
    requiredOrders: Math.ceil(expectedMeasureOrders * margin),
    stages: stageBreakdown,
  }
}

export function plan(name, target, overrides = {}) {
  if (!Object.hasOwn(loads, name) || !Object.hasOwn(TARGET_PORTS, target)) {
    throw Error('Unknown test')
  }
  const spec = loads[name]
  const warmupDuration = overrides.warmupDuration || DEFAULT_WARMUP_DURATION
  const useWarmup = overrides.warmup !== undefined ? Boolean(overrides.warmup) : spec.warmup
  const rate = overrides.rate ? Number(overrides.rate) : spec.rate
  const duration = overrides.duration || spec.duration
  const maxVUs = overrides.maxVUs ? Number(overrides.maxVUs) : spec.maxVUs
  const preAllocatedVUs = Math.min(maxVUs, overrides.preAllocatedVUs ? Number(overrides.preAllocatedVUs) : spec.preAllocatedVUs)

  const scenarios = {}
  if (useWarmup) {
    scenarios.warmup = {
      executor: 'constant-arrival-rate',
      rate: 5,
      timeUnit: '1s',
      duration: warmupDuration,
      preAllocatedVUs: 5,
      maxVUs: 10,
      tags: { phase: 'warmup', scenario_name: name },
    }
  }
  const measure = {
    executor: spec.executor,
    timeUnit: '1s',
    preAllocatedVUs,
    maxVUs,
    startTime: useWarmup ? warmupDuration : '0s',
    tags: { phase: 'measure', scenario_name: name },
  }
  if (spec.executor === 'constant-arrival-rate') {
    measure.rate = rate
    measure.duration = duration
  } else {
    measure.startRate = spec.startRate
    measure.stages = spec.stages
  }
  scenarios.measure = measure

  return {
    scenarios,
    strictSlo: spec.strictSlo,
    isWrite: spec.write,
    minFixtures: preAllocatedVUs,
    url: `http://127.0.0.1:${TARGET_PORTS[target]}/api/v1`,
  }
}
