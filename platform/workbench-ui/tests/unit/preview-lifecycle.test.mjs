import test from 'node:test';
import assert from 'node:assert/strict';
import {PreviewLifecycle} from '../../src/preview/preview-lifecycle.js';
const digest=`sha256:${'a'.repeat(64)}`;
const item={packageDigest:digest,catalogGeneration:'1'};
const descriptor={frontend:{mode:'iframe',entry:'frontend/index.html',previewContextProfile:'PACKAGE_PREVIEW_V1',requestedCapabilities:[]}};
const session=(id)=>({sessionId:id,requestId:`request-${id}`,spaceId:'space',pageInstanceId:`page-${id}`,nodeId:`node-${id}`,packageDigest:digest,
  catalogGeneration:'1',sessionRevision:'1',phase:'ACTIVE',readOnly:false,contextKind:'PACKAGE_PREVIEW',persistedGraphRevision:null,
  resourceAccess:'READY',resourceBase:`http://127.0.0.1/plugin/t06/space/grant/${'A'.repeat(43)}/`,deadlineMillis:'2000000000000'});
const deferred=()=>{let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b});return {promise,resolve,reject};};
function setup(overrides={}) {
  const closed=[],states=[];let number=0;
  const api={createSession:async(s,body)=>({...session('one'),requestId:body.requestId}),querySession:async()=>({...session('one'),requestId:'request-1'}),queryRequest:async(s,id)=>({...session('one'),requestId:id}),
    closeSession:async(space,id)=>{closed.push(id);return {...session(id),phase:'CLOSING',resourceAccess:'CLOSING',resourceBase:null};},...overrides};
  const lifecycle=new PreviewLifecycle({api,spaceId:'space',onChange:state=>states.push(state),id:()=>`request-${++number}`});
  return {lifecycle,api,closed,states};
}
test('reload preserves only host draft and obtains a fresh session/page identity',async()=>{
  let count=0; const f=setup({createSession:async(s,body)=>({...session(++count===1?'one':'two'),requestId:body.requestId})});
  await f.lifecycle.open(item,descriptor); f.lifecycle.stage({large:'9223372036854775807',nullable:null});
  await f.lifecycle.reload();
  assert.equal(f.lifecycle.state.session.pageInstanceId,'page-two');
  assert.deepEqual(f.lifecycle.state.draft,{large:'9223372036854775807',nullable:null});
  assert.deepEqual(f.closed,['one']); assert.equal(f.lifecycle.state.closures[0].phase,'CLOSING');
});
test('a late create after close is released, never shown and never labelled already released',async()=>{
  const pending=deferred(); const f=setup({createSession:()=>pending.promise});
  const opening=f.lifecycle.open(item,descriptor); await Promise.resolve(); await f.lifecycle.close(); pending.resolve({...session('late'),requestId:'request-1'}); await opening;
  assert.notEqual(f.lifecycle.state.phase,'READY'); assert.equal(f.lifecycle.state.session,null);
  assert.ok(f.closed.includes('late')); assert.ok(f.lifecycle.state.closures.some(row=>row.sessionId==='late'&&row.phase==='CLOSING'));
});
test('unknown create is queried with original request, not silently created again',async()=>{
  const requests=[]; const f=setup({createSession:async(s,body)=>{requests.push(body.requestId);throw new Error('RESULT_UNKNOWN');},
    queryRequest:async(s,id)=>{requests.push(id);return {...session('one'),requestId:id};}});
  await f.lifecycle.open(item,descriptor); assert.equal(f.lifecycle.state.phase,'UNKNOWN');
  await f.lifecycle.resolveUnknown(); assert.equal(f.lifecycle.state.phase,'READY'); assert.deepEqual(requests,['request-1','request-1']);
});
test('changing package clears draft and stale polling cannot reopen a retired frame',async()=>{
  const pending=deferred(); const f=setup({querySession:()=>pending.promise}); await f.lifecycle.open(item,descriptor);
  f.lifecycle.stage({old:true}); const refreshing=f.lifecycle.refresh(); await f.lifecycle.close(); pending.resolve(session('one')); await refreshing;
  assert.equal(f.lifecycle.state.session,null); assert.notEqual(f.lifecycle.state.phase,'READY');
});
test('read-only prevents host staging and unsupported preview profile never creates a session',async()=>{
  const f=setup({createSession:async(s,body)=>({...session('one'),requestId:body.requestId,readOnly:true})}); await f.lifecycle.open(item,descriptor);
  assert.throws(()=>f.lifecycle.stage({changed:true}),/PREVIEW_READ_ONLY/);
  const bad=setup({createSession:()=>{throw new Error('must not call');}});
  await bad.lifecycle.open(item,{frontend:{...descriptor.frontend,previewContextProfile:null}});
  assert.equal(bad.lifecycle.state.phase,'FAILED'); assert.equal(bad.lifecycle.state.error,'PREVIEW_PROFILE_REQUIRED');
});

test('unknown close is retried against its original session and never falsely marked closing',async()=>{
  let closes=0; const f=setup({closeSession:async()=>{closes++;throw new Error('RESULT_UNKNOWN');}});
  await f.lifecycle.open(item,descriptor);await f.lifecycle.close();await f.lifecycle.refresh();
  assert.equal(closes,2);assert.equal(f.lifecycle.state.closures[0].phase,'UNKNOWN');
});

test('unknown retired creation is queried and closed when its original request becomes visible',async()=>{
  let visible=false;const f=setup({createSession:async()=>{throw new Error('RESULT_UNKNOWN');},
    queryRequest:async(s,id)=>{if(!visible)throw new Error('RESULT_UNKNOWN');return {...session('one'),requestId:id};}});
  await f.lifecycle.open(item,descriptor);await f.lifecycle.close();assert.equal(f.closed.length,0);
  visible=true;await f.lifecycle.refresh();assert.deepEqual(f.closed,['one']);assert.equal(f.lifecycle.state.closures[0].phase,'CLOSING');
});

test('expired session cannot accept new configuration even before the next server poll',async()=>{
  const f=setup({createSession:async(s,body)=>({...session('one'),requestId:body.requestId,deadlineMillis:'1'})});
  await f.lifecycle.open(item,descriptor);
  assert.throws(()=>f.lifecycle.stage({late:true}),/PREVIEW_EXPIRED/);
  assert.notEqual(f.lifecycle.state.phase,'READY');
});

test('a retired page is never remounted with the old identity after a transient query failure',async()=>{
  let count=0,fail=true;
  const f=setup({createSession:async(s,body)=>({...session(`s${++count}`),requestId:body.requestId}),
    querySession:async()=>{if(fail)throw new Error('RESULT_UNKNOWN');return {...session('s1'),requestId:'request-1'};}});
  await f.lifecycle.open(item,descriptor);f.lifecycle.stage({precise:'0.1234567890123456789'});
  await f.lifecycle.refresh();assert.equal(f.lifecycle.state.phase,'UNKNOWN');fail=false;
  await f.lifecycle.resolveUnknown();
  assert.notEqual(f.lifecycle.state.session.pageInstanceId,'page-s1');
  assert.equal(f.lifecycle.state.draft.precise,'0.1234567890123456789');
  assert.ok(f.closed.includes('s1'));
});

test('closure polling is fair after eight unknown requests',async()=>{
  const f=setup({queryRequest:async()=>{throw new Error('RESULT_UNKNOWN');},querySession:async()=>({...session('done'),phase:'CLOSED'})});
  for(let i=0;i<8;i++)f.lifecycle.closure({requestId:`unknown-${i}`},'UNKNOWN');
  f.lifecycle.closure({requestId:'request-done',session:session('done')},'CLOSING');
  await f.lifecycle.refresh();await f.lifecycle.refresh();
  assert.equal(f.lifecycle.state.closures.find(row=>row.sessionId==='done').phase,'CLOSED');
});

test('definite pre-admission rejection does not accumulate unknown close responsibilities',async()=>{
  let failing=true,count=0;
  const f=setup({createSession:async(s,body)=>{count++;if(failing)throw Object.assign(new Error('IDENTITY_REQUIRED'),{code:'IDENTITY_REQUIRED',status:401});return {...session('ok'),requestId:body.requestId};},
    queryRequest:async()=>{throw new Error('NOT_FOUND');}});
  for(let i=0;i<35;i++)await f.lifecycle.open(item,descriptor);
  failing=false;await f.lifecycle.open(item,descriptor);
  assert.equal(count,36);assert.equal(f.lifecycle.state.phase,'READY');assert.equal(f.lifecycle.state.closures.length,0);
});

test('repeated unknown creation retries its original request once absence is observed',async()=>{
  let failing=true;const identities=[];
  const f=setup({createSession:async(s,body)=>{identities.push(body.requestId);if(failing)throw new Error('RESULT_UNKNOWN');return {...session('ok'),requestId:body.requestId};},
    queryRequest:async()=>{throw Object.assign(new Error('SESSION_NOT_FOUND'),{status:404});}});
  for(let i=0;i<35;i++)await f.lifecycle.open(item,descriptor);
  failing=false;await f.lifecycle.open(item,descriptor);
  assert.equal(new Set(identities).size,1);assert.equal(f.lifecycle.state.phase,'READY');assert.equal(f.lifecycle.state.closures.length,0);
});

test('failed current query cannot starve closure polling and history never evicts an unknown responsibility',async()=>{
  const f=setup({querySession:async(s,id)=>{if(id==='one')throw new Error('RESULT_UNKNOWN');return {...session(id),phase:'CLOSED'};}});
  await f.lifecycle.open(item,descriptor);
  f.lifecycle.closure({requestId:'pending',session:session('done')},'CLOSING');
  await f.lifecycle.refresh();assert.equal(f.lifecycle.state.closures.find(row=>row.requestId==='pending').phase,'CLOSED');
  f.lifecycle.closure({requestId:'unknown'},'UNKNOWN');
  for(let i=0;i<40;i++)f.lifecycle.closure({requestId:`ended-${i}`,session:session(`ended-${i}`)},'CLOSED');
  assert.ok(f.lifecycle.state.closures.some(row=>row.requestId==='unknown'&&row.phase==='UNKNOWN'));
  assert.ok(f.lifecycle.state.closures.length<=32);
});
