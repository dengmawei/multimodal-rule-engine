import test from 'node:test';
import assert from 'node:assert/strict';
import {checkProjection,RunApi} from '../../src/run/diagnostics.js';
import {runAssessment,memberFacts} from '../../src/home/run-summary.js';
import {captureKey,comparePairs,memberCoverage,readPair} from '../../src/run/node-samples.js';
import {projection} from '../run-fixture.mjs';
import {pressureRun} from '../pressure-diagnosis.mjs';

const mean=row=>row.nodes.find(n=>n.nodeId==='mean');
function pair(pos,change=()=>{}) {
  const row=pressureRun(pos),node=mean(row);
  change(node.sample.trial,row,node);
  return readPair(row,node);
}
test('到期、明确失效与原事件过期独立，分母仅取冻结成员数',()=>{
  const data=projection();
  const row=data.items[0]=pressureRun();
  const [absent,recovered]=row.history;
  assert.deepEqual(memberCoverage(absent),{valid:39,complete:false});
  assert.deepEqual(memberCoverage(recovered),{valid:40,complete:true});
  assert.equal(memberCoverage(data.items[1]).complete,false);
  const member=absent.members[0];
  assert.equal(runAssessment(absent,true).kind,'issue');
  member.state='INVALIDATED';
  assert.equal(runAssessment(absent,true).kind,'unknown');
  member.invalidReason='UPSTREAM_EXPIRED';
  member.cause={assetId:'P061',businessPointId:'inlet'};
  checkProjection('plant',data);
  assert.equal(runAssessment(absent,true).kind,'issue');
  assert.match(memberFacts(absent.members),/明确失效 1/);
  assert.equal(runAssessment({...absent,eventExpired:true},true).kind,'unknown');
  member.state='VALID';
  assert.throws(()=>checkProjection('plant',data));
});
test('样本身份随空间、节点、运行、代次、事件和候选版本变化',()=>{
  const row=pressureRun(),key=captureKey('plant',row,mean(row));
  for(const field of ['graphId','operationId','runScope','version','ownerEpoch','groupId','eventId','latestVersion'])
    assert.notEqual(captureKey('plant',{...row,[field]:'other'},mean(row)),key);
  assert.notEqual(captureKey('other',row,mean(row)),key);
  assert.notEqual(captureKey('plant',row,row.nodes[0]),key);
});
test('同值连续位置允许对比，缺口、截断、覆盖或隔离证据不足时不通过',()=>{
  const a=pair(1),b=pair(2);
  assert.equal(comparePairs([a,b],false),'PASSED');
  for(const list of [[],[a],[a,a],[a,pair(3)],[b,a]])assert.equal(comparePairs(list,false),'INCONCLUSIVE');
  assert.equal(comparePairs([a,b],true),'INCONCLUSIVE');
  for(const change of [
    t=>t.inputDigest='wrong',t=>t.position='1',t=>t.graphId='other',t=>t.groupId='G1',
    t=>t.nodeId='other',t=>t.version='V3',t=>t.unit='Pa',t=>t.operationId='another',
    (t,r)=>t.runScope=r.runScope,(t,r)=>t.operationId=r.operationId,t=>t.truncated=true,
    t=>t.externalWrites=1,t=>t.coverage='PARTIAL',t=>t.releaseState='HELD',t=>t.phase='RUNNING',
    t=>t.assertionStatus='UNKNOWN',(t,r)=>r.members.pop(),(t,r)=>r.commit='UNCONFIRMED',
    (t,r,n)=>n.sample.coverage='PARTIAL',(t,r,n)=>delete n.sample.trial,
    (t,r,n)=>n.reading.value='0.78'
  ]) assert.equal(comparePairs([a,pair(2,change)],false),'INCONCLUSIVE',String(change));
  assert.equal(comparePairs([a,pair(2,t=>t.value='0.78')],false),'FAILED');
  assert.equal(comparePairs([a,pair(2,t=>t.occurrences=2)],false),'FAILED');
});
test('残缺的原帧和原请求在发出查证前拒绝',async()=>{
  const row=projection().items[2];
  let calls=0;
  const api=new RunApi({call:async()=>{calls++;}},'plant');
  for(const [kind,fields] of Object.entries({frames:['stageId','partitionId','commitSeq','nextPosition','frameDigest'],
    deliveries:['outputId','targetId','bindingVersion','effectId','attemptId','payloadDigest']})){
    for(const field of fields)await assert.rejects(api.inspect(row,kind,{...row[kind][0],[field]:undefined}));
  }
  assert.equal(calls,0);
});
