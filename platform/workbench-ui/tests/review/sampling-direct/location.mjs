// 在内存中只换一项，验证正式定位函数。此处不发请求，不补旧快照，不将离线反例计为浏览器实测。
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {locateSampling,samplingReceipt} from '../../../src/run/sampling-publication.js';

for(const mode of ['history','timely']){
  const read=name=>JSON.parse(readFileSync(new URL('./'+mode+'/'+name+'.json',import.meta.url),'utf8'));
  const {compiled:plan,runtimePlan}=read('services');
  const {observation:row,commands,run,returned,navigation}=read('approved');
  assert.equal(navigation,'direct');
  assert.equal(returned.focused,true);
  assert.equal(row.operationId,returned.operationId);
  assert.match(runtimePlan.compiledFingerprint,/^sha256:[0-9a-f]{64}$/);
  assert.notEqual(plan.planFingerprint,runtimePlan.compiledFingerprint);
  const receipt=samplingReceipt(plan,'start',commands.start);
  const status={...row,run};
  const running=run.graphRevision===plan.graphRevision&&run.planFingerprint===plan.planFingerprint;
  const locate=parent=>locateSampling({plan,status,receipt,running},[parent]);
  assert.equal(locate(row),row);
  assert.equal(locate({...row,planFingerprint:runtimePlan.compiledFingerprint}),undefined);
  for(const field of ['graphRevision','planFingerprint']){
    const missing={...row};
    delete missing[field];
    assert.equal(locate(missing),undefined);
  }
  console.log(mode,'original matched, compiled and missing fields rejected',row.operationId);
}
