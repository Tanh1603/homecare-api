export const loads = {
  smoke: [1, '10s'], baseline: [5, '1m'], load: [20, '2m'],
  catalog: [10, '1m'], search: [10, '1m'],
  booking: [5, '30s'], commerce: [5, '30s'], mixed: [10, '2m'],
  stress: [50, '2m'], spike: [50, '10s'], soak: [20, '30m'],
  autoscaling: [30, '5m'], recovery: [5, '3m'],
}
export function plan(name, target) {
  if (!Object.hasOwn(loads, name) || !['compose','k8s'].includes(target)) throw Error('Unknown test')
  const [vus, duration] = loads[name]
  const stages = [
    {duration: name === 'spike' ? '2s' : '20s', target: vus},
    {duration, target: vus}, {duration: '15s', target: 0},
  ]
  return {stages, url: 'http://127.0.0.1:' + (target === 'compose' ? 8080 : 18080) + '/api/v1'}
}
