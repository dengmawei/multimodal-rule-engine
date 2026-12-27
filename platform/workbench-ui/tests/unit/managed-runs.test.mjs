import {test} from 'node:test';
import assert from 'node:assert/strict';
import start from '../fixtures/managed-start.json' with {type:'json'};
import {currentManaged,lookupManaged,managedConfirmation} from '../../src/run/managed-runs.js';

const api=call=>({space:'plant',client:{call}});
const prepared={space:'plant',rule:'pump',run:'http-run',request:'missing',revision:'0',
  operation:'START',version:'v1',fingerprint:'sha256:'+'a'.repeat(64)};
const base='/api/control/spaces/plant/rules/pump/managed-runs/http-run';
test('受管状态和原意向分开读取，保留字符串精度，不能套用决定时的操作范围',async()=>{
  const calls=[];
  const host=api((url,method,body)=>{
    calls.push([url,method,body]);
    return url===base?{...start.atDecision,revision:'9007199254740994',interrupted:true}:start;
  });
  const past=await lookupManaged(host,'pump','http-run','missing');
  const now=await currentManaged(host,'pump','http-run');
  assert.equal(past.accepted,true);
  assert.equal(past.atDecision.revision,'1');
  assert.equal(now.revision,'9007199254740994');
  assert.deepEqual(calls,[[base+'/commands/missing','GET',null],[base,'GET',null]]);
  await assert.rejects(()=>currentManaged(host,'../x','run'));
  await assert.rejects(()=>lookupManaged(host,'pump','http-run','abc?'));
  assert.equal(calls.length,2);
});

test('确认仅传五字段，禁止补请求号、附加证明、错空间和重复发送',async()=>{
  const calls=[];
  const host=api((...args)=>{calls.push(args);return start;});
  for(const patch of [{fingerprint:null},{request:''},{revision:0},{space:'wrong'},
    {worker:'worker1'},{proof:{}},{operation:'PAUSE'}]){
    assert.throws(()=>managedConfirmation(host,{...prepared,...patch}));
  }
  const send=managedConfirmation(host,prepared);
  await assert.rejects(()=>send(false));
  assert.equal((await send(true)).accepted,true);
  await assert.rejects(()=>send(true));
  assert.equal(calls.length,1);
  assert.deepEqual(calls[0].slice(0,3),[base+'/commands/missing','POST',
    {revision:'0',operation:'START',version:'v1',fingerprint:prepared.fingerprint,confirmed:true}]);
});

test('409 缺准备与未知不同，超时、错原意向、503 不能重发，拒绝不推断成功',async()=>{
  for(const [result,expected] of [
    [{status:409,code:'RUN_PREPARATION_REQUIRED'},'blocked'],
    [{status:503},'unknown'],[{status:0},'unknown'],[{...start,requestedVersion:'v2'},'unknown'],
    [{...start,requestId:'not-missing'},'unknown']
  ]){
    let count=0;
    const send=managedConfirmation(api(()=>{count++;if('status' in result)throw result;return result;}),prepared);
    assert.deepEqual(await send(true),{[expected]:true,request:'missing'});
    await assert.rejects(()=>send(true));
    assert.equal(count,1);
  }
  const rejected=await lookupManaged(api(()=>({...start,result:'CONTROL_REVISION_CHANGED'})),
    'pump','http-run','missing');
  assert.equal(rejected.accepted,false);
  await assert.rejects(()=>managedConfirmation(api(()=>{throw {status:403};}),prepared)(true),e=>e.status===403);
});

test('拒收未知字段、错决定修订、分区重复、越界计数和越权操作',async()=>{
  for(const change of [v=>v.atDecision.revision='2',v=>v.atDecision.origins[0].epoch=1,
    v=>v.atDecision.allowedOperations=['MOVE'],v=>v.atDecision.origins.push(v.atDecision.origins[0]),
    v=>v.atDecision.origins[0].inheritedSequence='9223372036854775808',v=>v.atDecision.credential='extra',
    v=>v.result='MOVE',v=>v.atDecision.activeVersion='v4']){
    const sample=structuredClone(start);
    change(sample);
    await assert.rejects(()=>lookupManaged(api(()=>sample),'pump','http-run','missing'));
  }
  await assert.rejects(()=>currentManaged(api(()=>({...start.atDecision,interrupted:true,
    allowedOperations:['REVOKE']})),'pump','http-run'));
});
