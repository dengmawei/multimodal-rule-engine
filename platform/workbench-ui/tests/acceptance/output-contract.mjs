import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';
import {fixture,sample} from '../fixtures/output-sample.js';
import {reviewOutputs} from '../../src/graph/outputs/output-model.js';
import {previewOutput} from '../../src/graph/outputs/output-preview.js';

// 读取指定提交的独立包样例和模拟时钟，不需要切分支、复制依赖或启动外部服务。
const commit = process.argv[2];
assert.match(commit,/^[0-9a-f]{40}$/);
const read = path => execFileSync('git',['show',commit+':platform/operator-examples/result-output/'+path],
  {encoding:'utf8'});
const examples = JSON.parse(read('examples/targets.json'));
const clock = read('verify/clock.csv').trim().split(/\r?\n/).slice(1).map(line => line.split(','));
const ctx = fixture();
const {rows,blocked} = reviewOutputs(ctx);
assert.equal(blocked,false);
assert.deepEqual(rows.map(row => row.node.nodeId),['point','each','change','period']);
for (const row of rows) {
  const {config,resource} = examples.find(e => e.node === row.node.nodeId);
  assert.deepEqual(row.config,config);
  const {label,authorized,id,...snapshot} = row.target;
  assert.equal(id,config.target);
  assert.deepEqual(snapshot,{...resource,spaceId:ctx.spaceId});

  const expected = clock.filter(r => r[3] === row.node.nodeId && r[4] === 'PUBLISHED' && +r[2] <= sample.end)
    .map(r => [r[5],+r[6],r[7] ? +r[7] : null,r[8]]);
  const actual = previewOutput(row,sample).messages.map(m =>
    [id,m.eventTime.epochSeconds,m.plannedAt ?? null,m.fields.dp]);
  assert.deepEqual(actual,expected);
  console.log(row.node.nodeId,actual.length);
}
