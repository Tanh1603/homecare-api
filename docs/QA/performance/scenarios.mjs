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
