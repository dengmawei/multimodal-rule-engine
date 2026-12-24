import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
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
