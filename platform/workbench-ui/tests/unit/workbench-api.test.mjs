import test from 'node:test';
import assert from 'node:assert/strict';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
const digest=`sha256:${'a'.repeat(64)}`;
test('catalog exposes retained packages during revalidation without treating them as available',async()=>{
  const item={operationId:'operation',packageDigest:digest,state:'UPLOADED',catalogGeneration:'4',packageId:'test',packageVersion:'1',operatorType:'industrial.test'};
  const api=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async()=>Response.json({items:[item],nextAfter:null})});
  for(const state of ['UPLOADED','VALIDATING','REJECTED']) {
    item.state=state;assert.equal((await api.catalog('space')).items[0].state,state);
  }
  item.state='UNKNOWN_NEW_STATE';await assert.rejects(api.catalog('space'),/RESPONSE_INVALID/);
});
test('catalog preserves exact version eligibility and rejects unknown decisions',async()=>{
  const item={operationId:'operation',packageDigest:digest,state:'AVAILABLE',catalogGeneration:'2',
    packageId:'set-mean',packageVersion:'1.0.0',operatorType:'gewu.set.mean'};
  const api=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),
    fetch:async()=>Response.json({items:[item],nextAfter:null})});
  for(const selection of ['PENDING_REVIEW','LISTED','RECOMMENDED','RESTRICTED']){
    item.selection=selection;
    assert.deepEqual((await api.catalog('space')).items[0],item);
  }
  item.selection='LATEST';
  await assert.rejects(api.catalog('space'),/RESPONSE_INVALID/);
});
test('management calls keep bearer out of URLs and reject redirects/oversized replies',async()=>{
  const calls=[];
  const api=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async(url,options)=>{calls.push({url,options});return new Response('{"items":[],"nextAfter":null}');}});
  assert.deepEqual(await api.catalog('space'),{items:[],nextAfter:null});
  assert.equal(calls[0].options.credentials,'omit'); assert.equal(calls[0].options.redirect,'error');
  assert.equal(calls[0].options.headers.Authorization,'Bearer '+'T'.repeat(40)); assert.equal(calls[0].url.includes('T'.repeat(40)),false);
  const rejected=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async()=>new Response('x'.repeat(1048577))});
  await assert.rejects(rejected.catalog('space'),/RESPONSE_LIMIT/);
});
test('exact catalog revision and unknown operation errors preserve their meaning',async()=>{
  let payload={items:[{operationId:'operation',packageDigest:digest,state:'AVAILABLE',catalogGeneration:'9007199254740993',packageId:'test',packageVersion:'1',operatorType:'industrial.test',displayName:null}],nextAfter:null};
  const api=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async()=>Response.json(payload)});
  assert.equal((await api.catalog('space')).items[0].catalogGeneration,'9007199254740993');
  payload.items[0].catalogGeneration=9007199254740993;
  await assert.rejects(api.catalog('space'),/RESPONSE_INVALID/);
  const timeout=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async()=>{throw new Error('private connection detail');}});
  await assert.rejects(timeout.queryRequest('space','request'),error=>error.code==='RESULT_UNKNOWN'&&!error.message.includes('private'));
});
test('session responses are checked against request scope and preview contract',async()=>{
  const value={sessionId:'session',requestId:'request',spaceId:'space',pageInstanceId:'page',nodeId:'node',packageDigest:digest,
    catalogGeneration:'1',deadlineMillis:'2000000000000',sessionRevision:'0',phase:'ACTIVE',readOnly:false,
    contextKind:'PACKAGE_PREVIEW',persistedGraphRevision:null,resourceAccess:'READY',resourceBase:'http://127.0.0.1/plugin/t06/s/g/key/',pendingCode:null,closeReason:null};
  const api=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async()=>Response.json(value)});
  assert.equal((await api.queryRequest('space','request')).sessionId,'session');
  value.spaceId='foreign'; await assert.rejects(api.queryRequest('space','request'),/RESPONSE_INVALID/);
  value.spaceId='space'; value.persistedGraphRevision='1'; await assert.rejects(api.queryRequest('space','request'),/RESPONSE_INVALID/);
});

test('configuration validation echoes exact page and revisions and rejects stale results',async()=>{
  const session={spaceId:'space',sessionId:'session',pageInstanceId:'page',nodeId:'node',packageDigest:digest};
  const snapshot={config:{factor:'0.000000000000000001',nullable:null},editRevision:'9007199254740993',contextRevision:'2'};
  let sent,bad=false;
  const api=new WorkbenchApi({origin:'http://localhost:8100',bearer:'T'.repeat(40),fetch:async(url,options)=>{
    sent=JSON.parse(options.body);return Response.json({...sent,configJson:undefined,sessionId:'session',
      configDigest:`sha256:${'b'.repeat(64)}`,profile:'wp01-preview-schema-1',status:'VALID',keyword:'',instancePointer:'',schemaPointer:'',
      editRevision:bad?'1':sent.editRevision});}});
  const result=await api.validateConfiguration(session,snapshot,{requestId:'check'});
  assert.equal(result.status,'VALID');assert.equal(sent.configJson,JSON.stringify(snapshot.config));
  assert.equal(sent.editRevision,'9007199254740993');assert.equal(Object.hasOwn(sent,'actorId'),false);
  bad=true;await assert.rejects(api.validateConfiguration(session,snapshot,{requestId:'check-2'}),/RESPONSE_INVALID/);
});
