import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {readTrialDetail} from '../../../src/preview/saved-trial.js';

const root=process.argv[2]??fileURLToPath(new URL('../../review/isolated-trial/proxy/',import.meta.url));
const read=name=>JSON.parse(readFileSync(join(root,name+'.json'),'utf8'));

// 以原始 CSV 为业务预期，避免仅靠服务返回的 passed 或两组相互引用的值判断。
for(const name of ['timely','strict','alarm']){
  const {checks,calls,plan,material,runs}=read(name);
  const alarm=name==='alarm';
  const sample=alarm?'alarm-interruption':'unit-temperature-late-reading';
  assert.equal(material.sampleVersion,sample);
  const source=new URL('../../../../docs/pump-samples/v2/'+sample+'.csv',import.meta.url);
  const rows=readFileSync(source,'utf8').trim().split(/\r?\n/).slice(1).map(line=>line.split(','));
  const expected=rows.filter(r=>r[3]==='U01'&&r[9]==='business'&&r[12]==='FINAL'&&
    (alarm?r[4]==='alarm':r[4]==='held'&&r[5]===(name==='strict'?'complete-10':'timely-10')))
    .map(r=>({atMillis:Number(r[8])*1000,value:alarm?({trigger:'TRIGGERED',recover:'RECOVERED'})[r[10]]:String(Number(r[10]))}));
  assert.equal(expected.length,alarm?2:1);
  assert.deepEqual(material.expected,expected);
  assert.deepEqual(checks,{directPlan:200,anonymous:401,invalidBearer:403,oldPlan:409,stale:true,revoked:403});
  assert.deepEqual(calls.filter(c=>c.method!=='GET'),Array(2).fill({
    path:'/api/workbench/spaces/plant/graphs/g/isolated-trials',method:'POST',status:200
  }));
  assert.equal(runs.length,2);
  assert.notEqual(runs[0].report.reportId,runs[1].report.reportId);
  assert.notEqual(runs[0].output.namespace,runs[1].output.namespace);
  for(const {recordCount,...run} of runs){
    const {report,output}=run;
    assert.equal(recordCount,alarm?2:3);
    assert.equal(report.trial.outputMode,'ISOLATED');
    assert.equal(report.trial.request.action,'TRIAL');
    assert.deepEqual(report.trial.request.base,plan.data.plan.graph);
    assert.deepEqual(report.trial.plan,plan.data.plan);
    assert.equal(readTrialDetail(run,report,material).detail.status,'COMPLETED');
    assert.deepEqual(output.actual,expected);
    assert.deepEqual(output.trace.filter(t=>t.kind==='RESTART').map(t=>t.atMillis),alarm?[50001,170001]:[9000]);
    assert.equal(output.trace.filter(t=>t.decision==='LATE').length,name==='timely'?1:0);
    const path='/api/workbench/spaces/plant/trial-requests/'+report.trial.request.requestId;
    assert.ok(calls.some(c=>c.path===path&&c.status===200));
    assert.ok(calls.filter(c=>c.path===path+'/output'&&c.status===200).length>=2);
  }
  console.log(name,expected);
}

const {before,after,afterTakeover}=read('journal');
assert.deepEqual(before,after);
assert.deepEqual(before,afterTakeover);
assert.deepEqual([before.head.commitSeq,before.head.nextPosition],[1,22]);
assert.deepEqual(before.requests,[1,1]);
assert.deepEqual(before.effects.map(peer=>Object.keys(peer).length),[1,1]);
assert.deepEqual(before.statuses.map(s=>s.progress.receiptId.value).sort(),['saved-A-1','saved-B-1']);
const decode=s=>Buffer.from(s,'base64').toString();
assert.deepEqual(before.steps.flatMap(step=>step.changes.map(c=>decode(c.replacement))),['10','40']);
for(const key of ['points','downstream'])
  assert.deepEqual(before.steps.flatMap(step=>step[key].map(c=>decode(c.payload))),['25']);
console.log('journal snapshots equal, no added requests or effects');
