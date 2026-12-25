import assert from 'node:assert/strict'
import {plan,loads} from './scenarios.mjs'
for(const name of Object.keys(loads)){
  assert.equal(plan(name,'k8s').url,'http://127.0.0.1:18080/api/v1')
  assert.throws(()=>plan(name,'azure'))
}
assert.throws(()=>plan('unknown','compose'))
