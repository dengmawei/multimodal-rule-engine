import test from 'node:test';
import assert from 'node:assert/strict';
import {CatalogManagement} from '../../src/catalog/catalog-management.js';
const item={operationId:'install',packageDigest:`sha256:${'a'.repeat(64)}`,catalogGeneration:'9007199254740993'};
test('revalidation retains the existing accepted receipt action without claiming completion',async()=>{
  const model=new CatalogManagement({call:async()=>({operationId:'install',requestId:'request',action:'REVALIDATION_ACCEPTED',acceptedGeneration:'9007199254740994',previousAttemptId:'prior'})},'space',()=> 'request');
  await model.submit('revalidate',item,'reason','prior');assert.equal(model.current.phase,'CONFIRMED');assert.equal(model.current.receipt.status,undefined);
});
test('generation and installation receipt bindings cannot drift on submit or later query',async()=>{
  let receipt={operationId:'removal',requestId:'request',spaceId:'space',packageDigest:item.packageDigest,catalogOperationId:'foreign',expectedGeneration:item.catalogGeneration,acceptedGeneration:'9007199254740994',status:'DRAINING',pendingCode:null};
  const model=new CatalogManagement({call:async()=>({...receipt})},'space',()=> 'request');
  await model.submit('remove',item,'reason');assert.equal(model.current.phase,'UNKNOWN');
  receipt.catalogOperationId='install';receipt.acceptedGeneration='4';await model.query();assert.equal(model.current.phase,'UNKNOWN');
  receipt.acceptedGeneration='9007199254740994';await model.query();assert.equal(model.current.phase,'CONFIRMED');
  receipt.operationId='other';receipt.status='REMOVED';await model.query();assert.equal(model.current.phase,'UNKNOWN');assert.equal(model.current.receipt.status,'DRAINING');
});
test('unknown submit retains exact request; query never repeats the mutation',async()=>{
  const calls=[];const api={call:async(path,method,body)=>{calls.push({path,method,body});if(method==='POST')throw Object.assign(new Error(),{code:'RESULT_UNKNOWN'});return {operationId:'action',spaceId:'space',requestId:'request',packageDigest:item.packageDigest,action:'DISABLE',status:'SUCCEEDED',expectedGeneration:item.catalogGeneration,acceptedGeneration:'9007199254740994'};}};
  const model=new CatalogManagement(api,'space',()=> 'request');
  await model.submit('disable',item,'reason');assert.equal(model.current.phase,'UNKNOWN');
  assert.equal(model.current.requestId,'request');assert.equal(calls[0].body.expectedGeneration,item.catalogGeneration);
  await assert.rejects(model.submit('disable',item,'reason'),/QUERY_ORIGINAL_FIRST/);
  await model.query();assert.equal(model.current.phase,'CONFIRMED');assert.equal(calls.filter(c=>c.method==='POST').length,1);
});
test('malformed or wrong-scope receipt is unknown, never successful',async()=>{
  const model=new CatalogManagement({call:async()=>({status:'REMOVED',spaceId:'foreign'})},'space',()=> 'request');
  await model.submit('remove',item,'reason');assert.equal(model.current.phase,'UNKNOWN');assert.equal(model.current.error,'RESPONSE_INVALID');
});
test('denial is explicit, duplicate click cannot race, restore uses only original query',async()=>{
  let finish;const calls=[];const api={call:(path,method)=>{calls.push({path,method});return new Promise((yes,no)=>{finish=no;});}};
  const model=new CatalogManagement(api,'space',()=> 'request');const pending=model.submit('remove',item,'reason');
  await assert.rejects(model.submit('remove',item,'reason'),/QUERY_ORIGINAL_FIRST/);
  finish(Object.assign(new Error(),{code:'FORBIDDEN',status:403}));await pending;assert.equal(model.current.phase,'REJECTED');
  const lookup=model.restore('remove','saved-request');assert.equal(calls.at(-1).method,'GET');assert.match(calls.at(-1).path,/removal-requests\/saved-request$/);
  finish(Object.assign(new Error(),{code:'RESULT_UNKNOWN'}));await lookup;assert.equal(model.current.requestId,'saved-request');
});
test('a temporarily absent original request does not authorize a fresh mutation',async()=>{
  const api={call:async(path,method)=>{throw Object.assign(new Error(),{code:method==='POST'?'RESULT_UNKNOWN':'CATALOG_ACTION_NOT_FOUND',status:method==='POST'?0:404});}};
  const model=new CatalogManagement(api,'space',()=> 'request');await model.submit('disable',item,'reason');await model.query();
  assert.equal(model.current.phase,'UNKNOWN');await assert.rejects(model.submit('disable',item,'reason'),/QUERY_ORIGINAL_FIRST/);
});
test('receipt from another validation cycle cannot confirm the submitted action',async()=>{
  const model=new CatalogManagement({call:async()=>({operationId:'install',requestId:'request',action:'REVALIDATION_ACCEPTED',acceptedGeneration:'4',previousAttemptId:'foreign'})},'space',()=> 'request');
  await model.submit('revalidate',item,'reason','prior');assert.equal(model.current.phase,'UNKNOWN');
});
test('manual lookup cannot erase an unresolved write or its pinned binding',async()=>{
  let replies={};const api={call:async(path,method)=>{if(method==='POST')throw Object.assign(new Error(),{code:'RESULT_UNKNOWN'});return replies;}};
  const model=new CatalogManagement(api,'space',()=> 'original');await model.submit('disable',item,'reason');
  await assert.rejects(model.restore('remove','unrelated'),/QUERY_ORIGINAL_FIRST/);assert.equal(model.current.requestId,'original');
  replies={operationId:'action',requestId:'original',spaceId:'space',packageDigest:`sha256:${'b'.repeat(64)}`,action:'DISABLE',status:'SUCCEEDED',expectedGeneration:item.catalogGeneration,acceptedGeneration:'4'};
  await model.restore('disable','original');assert.equal(model.current.phase,'UNKNOWN');assert.equal(model.current.item.packageDigest,item.packageDigest);
});
