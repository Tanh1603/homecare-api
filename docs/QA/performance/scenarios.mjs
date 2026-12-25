const WARMUP_DURATION = '15s'
const BREAKPOINT_TIERS = [10, 20, 30, 40, 50, 60, 80, 100]

function buildBreakpointStages() {
  return BREAKPOINT_TIERS.flatMap((rps) => [
    { duration: '5s', target: rps },
    { duration: '25s', target: rps },
  ])
}

export const loads = {
  smoke: {
    executor: 'constant-arrival-rate',
    rate: 2,
    duration: '10s',
    preAllocatedVUs: 2,
    maxVUs: 4,
    warmup: false,
    strictSlo: true,
  },
  baseline: {
    executor: 'constant-arrival-rate',
    rate: 10,
    duration: '1m',
    preAllocatedVUs: 10,
    maxVUs: 30,
    warmup: true,
    strictSlo: true,
  },
  catalog: {
    executor: 'constant-arrival-rate',
    rate: 20,
    duration: '1m',
    preAllocatedVUs: 20,
    maxVUs: 50,
    warmup: true,
    strictSlo: true,
  },
  search: {
    executor: 'constant-arrival-rate',
    rate: 15,
    duration: '1m',
    preAllocatedVUs: 15,
    maxVUs: 45,
    warmup: true,
    strictSlo: true,
  },
  load: {
    executor: 'constant-arrival-rate',
    rate: 30,
    duration: '2m',
    preAllocatedVUs: 30,
    maxVUs: 80,
    warmup: true,
    strictSlo: true,
  },
  mixed: {
    executor: 'constant-arrival-rate',
    rate: 25,
    duration: '2m',
    preAllocatedVUs: 25,
    maxVUs: 75,
    warmup: true,
    strictSlo: true,
  },
  booking: {
    executor: 'constant-arrival-rate',
    rate: 5,
    duration: '30s',
    preAllocatedVUs: 5,
    maxVUs: 5,
    warmup: false,
    strictSlo: true,
  },
  commerce: {
    executor: 'constant-arrival-rate',
    rate: 5,
    duration: '30s',
    preAllocatedVUs: 5,
    maxVUs: 5,
    warmup: false,
    strictSlo: true,
  },
  breakpoint: {
    executor: 'ramping-arrival-rate',
    startRate: 10,
    stages: buildBreakpointStages(),
    preAllocatedVUs: 40,
    maxVUs: 150,
    warmup: true,
    strictSlo: false,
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
  },
  soak: {
    executor: 'constant-arrival-rate',
    rate: 25,
    duration: '30m',
    preAllocatedVUs: 25,
    maxVUs: 75,
    warmup: true,
    strictSlo: true,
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
  },
  recovery: {
    executor: 'constant-arrival-rate',
    rate: 10,
    duration: '3m',
    preAllocatedVUs: 10,
    maxVUs: 30,
    warmup: true,
    strictSlo: false,
  },
}

export function plan(name, target) {
  if (!Object.hasOwn(loads, name) || !['compose', 'k8s'].includes(target)) {
    throw Error('Unknown test')
  }
  const spec = loads[name]
  const scenarios = {}
  if (spec.warmup) {
    scenarios.warmup = {
      executor: 'constant-arrival-rate',
      rate: 5,
      timeUnit: '1s',
      duration: WARMUP_DURATION,
      preAllocatedVUs: 5,
      maxVUs: 10,
      tags: { phase: 'warmup', scenario_name: name },
    }
  }
  const measure = {
    executor: spec.executor,
    timeUnit: '1s',
    preAllocatedVUs: spec.preAllocatedVUs,
    maxVUs: spec.maxVUs,
    startTime: spec.warmup ? WARMUP_DURATION : '0s',
    tags: { phase: 'measure', scenario_name: name },
  }
  if (spec.executor === 'constant-arrival-rate') {
    measure.rate = spec.rate
    measure.duration = spec.duration
  } else {
    measure.startRate = spec.startRate
    measure.stages = spec.stages
  }
  scenarios.measure = measure

  return {
    scenarios,
    strictSlo: spec.strictSlo,
    minFixtures: spec.preAllocatedVUs,
    url: 'http://127.0.0.1:' + (target === 'compose' ? 8080 : 18080) + '/api/v1',
  }
}
