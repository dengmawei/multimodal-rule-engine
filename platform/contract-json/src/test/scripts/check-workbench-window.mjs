// 离线交叉检查。只读指定提交的独立输入与预期，不检出分支，也不从响应生成预期。
import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
import {readFileSync} from 'node:fs'

const read = path => JSON.parse(readFileSync(new URL('../resources/workbench/' + path, import.meta.url), 'utf8'))
const index = read('index.json')
const data = key => read(index.messages[key]).data
const show = path => execFileSync('git', ['show', index.oracleCommit + ':platform/' + path], {encoding: 'utf8'})
const name = 'unit-temperature-late-reading'
const input = JSON.parse(show('build-support/local-integration/pump-samples/v2/' + name + '.json'))
const csv = show('docs/pump-samples/v2/' + name + '.csv')
assert.equal(index.caseId, input.case)
assert.equal(index.caseVersion, input.version)
assert.equal(index.expectedRef, name + '.' + input.version + '.csv')
assert.equal(data('trial').expectationId, index.expectedRef)

// 此固定 CSV 无引号、字段内逗号或换行。若格式变化须显式复核。
assert.ok(!csv.includes('"'))
const [header, ...lines] = csv.trim().split(/\r?\n/).map(line => line.split(','))
const rows = lines.map(fields => {
  assert.equal(fields.length, header.length)
  const row = Object.fromEntries(header.map((key, i) => [key, fields[i]]))
  assert.equal(row.case, name)
  assert.equal(row.version, input.version)
  return row
})
const expected = (at, object, metric, target = 'business', result = null) => {
  const hits = rows.filter(r => +r.at === at && r.object === object && r.metric === metric && r.target === target
    && (result === null || r.result === result))
  assert.equal(hits.length, 1, [at, object, metric, target].join('/'))
  return hits[0]
}

const draft = data(index.pages.window)
assert.equal(draft.objectId, 'U01')
assert.equal(draft.minimumCoveragePercent, input.params.coveragePercent)
assert.equal(draft.validityMillis, input.params.ttl * 1000)
assert.equal(draft.windowMillis, input.params.width * 1000)
const inputs = input.actions.filter(action => action.id)
const diagnostic = data(index.delivery.before)
assert.equal(diagnostic.samples.length, inputs.length)
for (const [i, event] of diagnostic.samples.entries()) {
  const oracle = inputs[i]
  assert.equal(event.eventId, oracle.id)
  assert.equal(event.deviceId, oracle.local[0])
  assert.equal(event.sampledAtMillis, oracle.sample * 1000)
  assert.equal(event.takenOverAtMillis, oracle.at * 1000)
  assert.equal(event.value, oracle.fields.temperature)
  assert.equal(event.validUntilMillis - event.sampledAtMillis, input.params.ttl * 1000)
}

for (const frame of index.timeline) {
  const at = frame.atMillis / 1000
  for (const branch of ['timely', 'complete']) {
    const view = data(frame[branch])
    if (branch === 'timely' && at === 13) {
      assert.deepEqual(view.result, data('timely-12').result)
      continue
    }
    const metric = branch === 'timely' && at === 12 ? 'cutoff' : 'held'
    const row = expected(at, view.context.objectId, metric, 'business', branch + '-10')
    assert.equal(view.context.startMillis, +row.start * 1000)
    assert.equal(view.context.endMillis, +row.end * 1000)
    assert.equal(view.result.unit, row.unit)
    assert.equal(view.result.value, row.value === '' ? null : +row.value)
    if (row.status === 'WAIT') {
      assert.equal(view.result.state, 'WAITING')
      assert.equal(view.finalizedAtMillis, null)
      assert.equal(row.reason, 'need-progress')
    } else {
      assert.equal(view.result.state, 'FINAL')
      assert.equal(view.result.resultKey, row.result)
      assert.equal(view.result.resultRevision, row.revision)
      assert.equal(view.finalizedAtMillis, (branch === 'timely' ? 10 : 13) * 1000)
    }
    if (row.status !== 'FINAL') continue
    for (const member of view.members) {
      const held = expected(at, member.objectId, 'held')
      assert.equal(member.mean, +held.value)
      const segments = member.segments.map(s =>
        s.eventId + '@' + s.startMillis / 1000 + '-' + s.endMillis / 1000)
      assert.equal(segments.join('+'), held.reason)
      assert.equal(member.coveredMillis, draft.windowMillis)
    }
  }
}
const waiting = data('complete-12')
const current = expected(12, 'P101', 'current')
assert.equal(waiting.members.find(m => m.objectId === 'P101').currentEventId, current.result)
assert.equal(waiting.samples.find(s => s.eventId === current.result).value, +current.value)
assert.equal(data('timely-10').cutoffMillis, input.actions.find(a => a.action === 'deadline').at * 1000)
assert.equal(data('complete-13').trustedThroughMillis, input.actions.find(a => a.action === 'progress').through * 1000)

assert.deepEqual(diagnostic.result, data('complete-13').result)
assert.equal(diagnostic.computation, 'COMMITTED')
assert.equal(diagnostic.context.observedAtMillis, index.delivery.atMillis)
const lookup = data(index.delivery.lookup)
const after = data(index.delivery.after)
assert.deepEqual(lookup, diagnostic.targets.find(t => t.original.targetId === 'B').original)
assert.deepEqual(lookup, after.original)
assert.equal(after.confirmedAtMillis, index.delivery.lookupAtMillis)
for (const action of input.actions.filter(a => a.target)) {
  const row = expected(action.at, diagnostic.context.objectId, 'receipt', action.target)
  const target = action.action === 'lookup' ? after : diagnostic.targets.find(t => t.original.targetId === action.target)
  assert.equal(target.original.attemptId, action.attempt)
  assert.equal(target.receipt, action.receipt)
  assert.equal(target.receipt, row.status)
  assert.equal(row.reason, action.action + '-' + target.original.attemptId)
  assert.equal(target.sendCount, 1)
  assert.equal(target.confirmedAtMillis, action.receipt === 'CONFIRMED' ? action.at * 1000 : null)
}
console.log(index.fixtureVersion, name, input.version, index.oracleCommit)
console.log('D1/P101 + D2/P102 → U01 | 10s 26 ℃ | 12s WAIT, current 30 ℃ | 13s 28 ℃, A-1 CONFIRMED, B-1 UNKNOWN | 14s B-1 CONFIRMED, sends=1')
