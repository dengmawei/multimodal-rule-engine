import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {bindComparison,bindResults} from '../acceptance/pump-journey/bridge.mjs';
import {comparePairs,readPair} from '../../src/run/node-samples.js';
import {directorySample} from '../acceptance/pump-journey/sample.mjs';
import {observations} from '../acceptance/pump-journey/observations.mjs';
import {buildScope,pressureGroups,settingsFrom} from '../../src/graph/batch/pressure-scope.js';
import {RunApi,checkProjection} from '../../src/run/diagnostics.js';
import {focusCounts,summarizeRuns} from '../../src/home/run-summary.js';

function repaired(mode) {
  const {data,catalog}=directorySample(mode);
  const asset=data.assets.find(a=>a.assetId==='P061');
  asset.points[0].binding={...catalog.points[0],stream:catalog.stream.ref,bindingRevision:'1'};
  asset.revision='3';
  return data;
}
const review=data=>buildScope(pressureGroups(data),false,new Set(['P062']),settingsFrom());

test('同码混合来源误绑不能加入生产范围，修正后两套范围逐泵一致',()=>{
  const local=repaired('local'),hybrid=repaired('hybrid');
  const inlet=data=>data.assets.find(a=>a.assetId==='P061').points[0].binding;
  const expected=inlet(hybrid).stream;
  assert.notEqual(inlet(local).stream.sourceInstanceId,expected.sourceInstanceId);
  assert.equal(inlet(hybrid).fieldPath,'properties.p_in');
  inlet(hybrid).stream=inlet(local).stream;
  assert.equal(review(hybrid).allowed,false);
  assert.deepEqual(review(hybrid).blocked.map(row=>row.id),['P061']);
  inlet(hybrid).stream=expected;
  assert.equal(review(hybrid).allowed,true);
  assert.deepEqual(review(hybrid).scope,review(local).scope);
});

test('直报点失绑或误入生产范围时禁止生成百泵观测',()=>{
  const data=repaired('hybrid');
  const {scope}=review(data);
  const wrong=structuredClone(scope);
  wrong.members[0].id='P062';
  assert.throws(()=>observations('hybrid',data,wrong),/排除直报泵/);
  data.assets.find(a=>a.assetId==='P062').points[0].binding=null;
  assert.throws(()=>observations('hybrid',data,scope),/缺少 P062 直报来源/);
});

test('三个运行身份、单组过期、直报席位和周期原时间均能独立核对',()=>{
  const data=repaired('local');
  const items=observations('local',data,review(data).scope);
  checkProjection('plant-a',{spaceId:'plant-a',sequence:'1',observedAt:'2026-12-22T02:00:20Z',items});
  const [u,a,b,h]=items;
  assert.deepEqual(focusCounts(summarizeRuns(items,true,5).rows),{running:3,missing:0,receipt:1});
  assert.equal(u.members.some(m=>m.assetId==='P062'),false);
  assert.deepEqual([...a.members,...b.members].map(m=>m.assetId),
    Array.from({length:100},(_,i)=>'P'+String(i+1).padStart(3,'0')));
  const means=row=>row.history.map(s=>s.nodes.find(n=>n.nodeId==='mean').reading?.value);
  assert.deepEqual(means(a),['0.8','0.8','0.8']);
  assert.deepEqual(means(b),['0.7975',undefined,'0.79']);
  assert.deepEqual(b.history[1].members.filter(m=>m.state==='EXPIRED').map(m=>m.assetId),['P061']);
  assert.deepEqual(h.history.map(s=>s.deliveries.length),[0,0]);
  assert.equal(h.history[0].members[0].state,'INVALIDATED');
  assert.equal(h.history[1].nodes[1].nextDueAt,'2026-12-22T02:00:20.000Z');
  const body='{"groupId":"GB20","mean":0.79,"sampleTime":"2026-12-22T02:00:16.000Z"}';
  const digest='sha256:'+createHash('sha256').update(body).digest('hex');
  assert.deepEqual(h.deliveries.map(d=>[d.targetId,d.state,d.payloadDigest]),
    [['A','ACKNOWLEDGED',digest],['B','UNKNOWN',digest]]);
});

test('回执错配不得结清，已确认目标和缺尝试目标不发查证',async()=>{
  const data=repaired('hybrid');
  const h=observations('hybrid',data,review(data).scope).at(-1);
  const [a,b]=h.deliveries;
  const calls=[];
  const api=new RunApi({call:async(path,method)=>{
    calls.push(method);
    const query=Object.fromEntries(new URL(path,'http://localhost').searchParams);
    return {...query,attemptId:'local-try-B',state:'ACKNOWLEDGED',receiptId:'wrong'};
  }},'plant-a');
  for (const item of [a,{...b,attemptId:null},b]) {
    await assert.rejects(api.inspect(h,'deliveries',item),/INVALID_OBSERVATION/);
  }
  assert.deepEqual(calls,['GET']);
  assert.equal(b.state,'UNKNOWN');
});

for (const mode of ['local','hybrid']) test(mode+' 联验归档的提交、订阅和原回执相互吻合',()=>{
  const path=new URL('../../../docs/pump-journey/linked/'+mode+'.json',import.meta.url);
  const {result,checks,answers,receipts}=JSON.parse(readFileSync(path));
  const data=repaired(mode);
  const project=()=>bindResults(observations(mode,data,review(data).scope),result);
  checkProjection('plant-a',{spaceId:'plant-a',sequence:'1',observedAt:'2026-12-22T02:00:20Z',items:project()});
  assert.deepEqual([result.U,result.V,result.H].map(r=>[r.commitSeq,r.nextPosition]),[[1,100],[1,103],[6,4]]);
  for (const [reader,key,count,invalid] of [['V','P061-16000',2,0],['H','GB20-16000',3,1]]) {
    const view=result[reader+'-subscription'],[sub]=view.subscriptions;
    const event=result[key].point??result[key];
    assert.equal('sha256:'+view.eventId,event.updateId);
    assert.deepEqual([sub.id,sub.state,sub.verifiedThrough,sub.count,sub.invalidations],
      [reader,'CURRENT',String(count+invalid),count,invalid]);
  }
  assert.equal(checks.length,2);
  assert.deepEqual(checks[0],checks[1]);
  assert.deepEqual(answers.map(r=>r.state),['UNKNOWN','ACKNOWLEDGED']);
  assert.deepEqual(receipts.requestsA.map(r=>r.method),['PUT']);
  assert.deepEqual(receipts.requestsB.map(r=>[r.method,r.fault]),[['PUT','LOST'],['GET','UNAVAILABLE'],['GET','NONE']]);
  for (const target of result.deliveries) {
    const id=target.targetId;
    const effects=receipts['effects'+id];
    assert.deepEqual(Object.keys(effects),[target.effectId]);
    const {payload,proof,attemptId}=effects[target.effectId];
    assert.equal('sha256:'+createHash('sha256').update(payload).digest('hex'),target.payloadDigest);
    const body=JSON.parse(payload);
    assert.equal(body.outputId,result['waiting-18000'].outputId.value);
    assert.deepEqual([body.fields.mean,body.eventTime.epochSeconds,body.plannedAt],[.79,16,20000]);
    assert.equal(proof.receiptId,id==='A'?target.receiptId:answers[1].receiptId);
    const records=[target,...receipts['requests'+id],...id==='B'?[...checks,...answers]:[]];
    for (const row of records) assert.deepEqual([row.effectId,row.attemptId,row.payloadDigest],
      [proof.effectId,attemptId,proof.payloadDigest]);
  }
  result['GB20-15000'].expired=['P062'];
  assert.throws(project,assert.AssertionError);
});

for (const mode of ['local','hybrid']) test(mode+' 真实连续位置的隔离对比，缺员或释放证据缺失不能通过',()=>{
  const path=new URL('../../../docs/node-diagnosis/joint/'+mode+'.json',import.meta.url);
  const {result,receipts,checks}=JSON.parse(readFileSync(path));
  const data=repaired(mode);
  const {comparison}=result;
  const pairs=comparison.pairs.map(({ms,position,inputDigest,value},index)=>{
    assert.equal(result['members-'+position],inputDigest);
    assert.equal(result['GB20-'+ms].point.fields.mean,value);
    const row=bindResults(observations(mode,data,review(data).scope),result)[2];
    bindComparison(row,comparison,index);
    const node=row.nodes.find(n=>n.nodeId==='mean');
    const pair=readPair(row,node);
    assert.equal(readPair({...row,members:row.members.slice(1)},node).status,'INCONCLUSIVE');
    delete node.sample.trial.releaseState;
    assert.equal(readPair(row,node).status,'INCONCLUSIVE');
    return pair;
  });
  assert.deepEqual(pairs.map(p=>[p.position,p.value,p.candidate]),[['99','0.7975','0.7975'],['100','0.7975','0.7975']]);
  assert.notEqual(pairs[0].inputDigest,pairs[1].inputDigest);
  assert.equal(comparePairs(pairs,false),'PASSED');
  assert.equal(comparePairs(pairs.slice(1),false),'INCONCLUSIVE');
  assert.deepEqual(receipts.requestsB.map(r=>r.method),['PUT','GET','GET']);
  assert.deepEqual(checks,[checks[0],checks[0]]);
  assert.equal(checks[0].attemptId,receipts.requestsB[0].attemptId);
});
