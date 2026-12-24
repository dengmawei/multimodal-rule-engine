import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {GraphApi} from '../../src/api/graph-api.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';

const load = name => JSON.parse(readFileSync(new URL('../../../docs/sampling/trial/'+name+'.json',import.meta.url)));
async function replay(report, request = load('request')) {
  const client = new WorkbenchApi({origin:'http://localhost',bearer:'t'.repeat(32),
    fetch: async (url,options) => {
      assert.equal(url,'http://localhost/api/workbench/spaces/plant/graphs/pressure/sampling-trial');
      assert.equal(options.method,'POST');
      assert.deepEqual(JSON.parse(options.body),request);
      return Response.json(report);
    }});
  return new GraphApi(client,'plant').samplingTrial('pressure',request);
}

test('消费 Worker 实测双版本报告，按对象区分 5/4/2 和字段差异', async () => {
  const report = await replay(load('result'));
  assert.equal(report.base.status,'PASSED');
  assert.deepEqual(report.base.assertions.map(a=>a.observedOccurrences),[5,4,2,5]);
  assert.equal(report.candidate.status,'FAILED');
  assert.equal(report.comparison,'DIFFERENT');
  const request = {...load('request'),captureLimit:12};
  const limited = await replay(load('short'),request);
  assert.equal(limited.comparison,'INCONCLUSIVE');
  assert.equal(limited.base.status,'INCONCLUSIVE');
});

test('不同计划、复用同一运行、输入漂移或证据缺口不能认作成功', async () => {
  for (const change of [
    r => {r.base.evidence.planFingerprint = r.candidate.evidence.planFingerprint;},
    r => {r.candidate.evidence.runScope = r.base.evidence.runScope;},
    r => {r.fixture.rows[1].values.inlet = 10;},
    r => {r.base.coverage = [];},
    r => {r.base.evidence.observations.pop();},
    r => {r.base.assertions[0].observedOccurrences = 4;},
    r => {r.base.evidence.observations.find(o=>o.nodeId==='http'&&o.atMillis>0).fields='{"value":91}';},
    r => {r.candidate.assertions[0].status='PASSED';r.candidate.status='PASSED';},
    r => {r.comparison = 'SAME';}
  ]) {
    const result = load('result');
    change(result);
    await assert.rejects(replay(result),{code:'RESPONSE_INVALID'});
  }
});
