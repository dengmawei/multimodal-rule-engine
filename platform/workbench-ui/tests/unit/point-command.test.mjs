import test from 'node:test';
import assert from 'node:assert/strict';
import {RunApi} from '../../src/run/diagnostics.js';

test('启动响应必须对应原发布、原请求及新的控制修订，查证只用 GET',async()=>{
  const intent={requestId:'request',action:'START',graphId:'graph',graphRevision:'1',
    controlRevision:'7',planFingerprint:'sha256:'+'a'.repeat(64)};
  const receipt={...intent,phase:'CONFIRMED',revision:'8',instance:'RUNNING',effectiveOperation:'run'};
  const calls=[];
  let response=receipt;
  const api=new RunApi({call:async(path,method='GET')=>{calls.push([path,method]);return response;}},'plant');
  assert.equal((await api.command(intent,false)).phase,'CONFIRMED');
  for(const patch of [{graphRevision:'2'},{requestId:'other'},{action:'PUBLISH'},{revision:'7'},
    {instance:'STOPPED'},{effectiveOperation:null},{planFingerprint:'different'}]){
    response={...receipt,...patch};
    assert.equal(await api.command(intent,true),null);
  }
  assert.deepEqual(calls[0],['/api/control/spaces/plant/point-rules/graph/commands','POST']);
  for(const call of calls.slice(1))assert.deepEqual(call,[calls[0][0]+'/request','GET']);
});

test('交接只接受同一运行、控制修订和真实切点的确认，未知时查证原请求',async()=>{
  const {transferable,permits,intentFor,checkTransfer}=await import('../../src/run/diagnostics.js');
  const row={operationId:'op',runScope:'op',version:'V3',latestVersion:'V4',ownerEpoch:'1',controlRevision:'3',
    actions:['ACTIVATE'],instance:'RUNNING',transfer:{segments:[],nextPosition:'3',commitSeq:'3'},
    ACTIVATE:{from:'V3',to:'V4',affected:[],differences:[]}};
  checkTransfer(row);
  const intent=intentFor(row,'ACTIVATE','transfer');
  assert.ok(permits(row,intent));
  assert.ok(!permits({...row,ownerEpoch:'2'},intent));
  assert.ok(!transferable({...row,instance:'STOPPED'},'ACTIVATE'));
  assert.ok(!transferable({...row,ACTIVATE:{...row.ACTIVATE,affected:['associate']}},'ACTIVATE'));
  assert.throws(()=>checkTransfer({...row,latestVersion:'V5'}));
  const confirmed={...intent,phase:'CONFIRMED',revision:'4',instance:'RUNNING',effectiveOperation:'op',
    effectiveVersion:'V4',nextPosition:'3'};
  const calls=[];
  let receipt;
  const api=new RunApi({call:async(path,method='GET')=>{calls.push([path,method]);return receipt;}},'plant');
  assert.equal(await api.command(intent,false),null);
  for(const patch of [{instance:'STOPPED'},{effectiveOperation:'other'},{revision:'3'},
    {effectiveVersion:'V3'},{ownerEpoch:'9'},{nextPosition:null}]){
    receipt={...confirmed,...patch};
    assert.equal(await api.command(intent,true),null);
  }
  receipt=confirmed;
  assert.match((await api.command(intent,true)).message,/V4/);
  assert.equal(calls[0][1],'POST');
  for(const call of calls.slice(1))assert.deepEqual(call,['/api/control/spaces/plant/runs/op/commands/transfer','GET']);
});
