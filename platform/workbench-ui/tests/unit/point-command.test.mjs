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
