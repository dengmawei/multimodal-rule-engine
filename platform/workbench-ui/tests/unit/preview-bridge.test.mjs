import test from 'node:test';
import assert from 'node:assert/strict';
import { PreviewBridge } from '../../src/preview/preview-bridge.js';
import { copyWireValue, canonicalWireValue } from '../../src/preview/wire-values.js';

const binding={sessionId:'session',pageInstanceId:'page',nodeId:'node',spaceId:'space',packageDigest:`sha256:${'a'.repeat(64)}`};
const ready={type:'READY',payload:{bridgeVersions:['1'],requiredCapabilities:[],optionalCapabilities:['config.validate']}};
function fixture(options={}) {
  const sent=[],changes=[],diagnostics=[],states=[],timers=new Map(); let seq=0;
  const bridge=new PreviewBridge({binding,initialConfig:{temperature:'26.85',large:'9223372036854775807',nullable:null},
    requestedCapabilities:['config.validate'],supportedCapabilities:[],send:msg=>sent.push(msg),onChange:value=>changes.push(value),
    onDiagnostic:code=>diagnostics.push(code),onState:state=>states.push(state),id:()=>`request-${++seq}`,
    schedule:(fn)=>{const id=++seq;timers.set(id,fn);return id;},unschedule:id=>timers.delete(id),...options});
  function message(type,payload={},editRevision=bridge.snapshot().editRevision,requestId='page-request') {
    const {spaceId,...envelopeBinding}=binding;
    return {bridgeVersion:'1',...envelopeBinding,type,payload,editRevision,contextRevision:bridge.snapshot().contextRevision,requestId};
  }
  function activate() {
    bridge.receive(ready); const init=sent.at(-1); assert.equal(init.type,'INIT');
    bridge.receive(message('INIT_ACK',{},'0',init.requestId)); assert.equal(bridge.state,'ACTIVE');
  }
  return {bridge,sent,changes,diagnostics,states,timers,message,activate};
}
test('wire snapshots preserve exact strings, missing/null and reject private or unbounded values',()=>{
  const value={large:'9223372036854775807',decimal:'0.000000000000000001',nullValue:null,list:[false,1.25]};
  assert.deepEqual(copyWireValue(value),value); assert.equal(Object.hasOwn(copyWireValue(value),'missing'),false);
  assert.equal(canonicalWireValue({b:1,a:null}),canonicalWireValue({a:null,b:1}));
  const cyclic={}; cyclic.self=cyclic;
  let touched=false; const getter=Object.defineProperty({},'x',{enumerable:true,get(){touched=true;return 1;}});
  for(const invalid of [undefined,1n,NaN,Infinity,new Date(),new Map(),cyclic,getter,{bad:undefined},new Array(2),'x'.repeat(65537)])
    assert.throws(()=>copyWireValue(invalid));
  assert.equal(touched,false);
});
test('handshake fixes bindings and baseline without granting an unsupported capability',()=>{
  const f=fixture(); f.activate();
  assert.deepEqual(f.sent[0].payload.context.capabilities,[]);
  assert.equal(f.sent[0].payload.context.persistedGraphRevision,null);
  assert.equal(f.sent[0].payload.context.contextKind,'PACKAGE_PREVIEW');
  assert.equal(f.sent[0].payload.config.large,'9223372036854775807');
  const bad=fixture(); bad.bridge.receive({...ready,payload:{...ready.payload,requiredCapabilities:['runtime.state']}});
  assert.equal(bad.bridge.state,'ERROR'); assert.ok(bad.diagnostics.includes('BRIDGE_CAPABILITY_UNAVAILABLE'));
});
test('stale or differently bound messages cannot overwrite draft; equal revision different content fails',()=>{
  const f=fixture(); f.activate();
  const config={value:'1.000000000000000001',large:'9223372036854775807'};
  f.bridge.receive(f.message('CONFIG_CHANGED',{config},'9007199254740993'));
  config.value='mutated-after-delivery';
  assert.equal(f.bridge.snapshot().config.value,'1.000000000000000001');
  f.bridge.receive(f.message('CONFIG_CHANGED',{config:{old:true}},'3'));
  f.bridge.receive({...f.message('CONFIG_CHANGED',{config:{wrong:true}},'9007199254740994'),pageInstanceId:'old-page'});
  assert.equal(f.changes.length,1);
  f.bridge.receive(f.message('CONFIG_CHANGED',{config:{conflict:true}},'9007199254740993'));
  assert.ok(f.diagnostics.includes('EDIT_REVISION_CONFLICT')); assert.equal(f.changes.length,1);
});
test('read-only and context changes invalidate old edit and validation authority',async()=>{
  let finish; const f=fixture({supportedCapabilities:['config.validate'],validate:()=>new Promise(resolve=>finish=resolve)}); f.activate();
  f.bridge.receive(f.message('REQUEST',{capability:'config.validate',config:f.bridge.snapshot().config},'0','validation'));
  await Promise.resolve(); f.bridge.setReadOnly(true);
  finish({valid:true}); await new Promise(resolve=>setImmediate(resolve));
  assert.equal(f.sent.some(m=>m.type==='RESPONSE'&&m.requestId==='validation'&&m.payload.ok),false);
  f.bridge.receive(f.message('CONFIG_CHANGED',{config:{changed:true}},'1'));
  assert.equal(f.changes.length,0); assert.ok(f.diagnostics.includes('PREVIEW_READ_ONLY'));
});
test('GET_CONFIG response is correlated and cannot roll back a newer edit',async()=>{
  const f=fixture(); f.activate(); const pending=f.bridge.getConfig(); const request=f.sent.at(-1);
  f.bridge.receive(f.message('CONFIG_CHANGED',{config:{fresh:true}},'2'));
  f.bridge.receive(f.message('CONFIG_RESULT',{config:{stale:true}},'1',request.requestId));
  await assert.rejects(pending,/STALE_SNAPSHOT/); assert.deepEqual(f.bridge.snapshot().config,{fresh:true});
});
test('cancel/dispose and edits suppress late async completion; no save success is invented',async()=>{
  let finish; const f=fixture({supportedCapabilities:['config.validate'],validate:()=>new Promise(resolve=>finish=resolve)}); f.activate();
  f.bridge.receive(f.message('REQUEST',{capability:'config.validate',config:f.bridge.snapshot().config},'0','validation'));
  await Promise.resolve(); f.bridge.dispose(); finish({valid:true}); await new Promise(resolve=>setImmediate(resolve));
  assert.equal(f.sent.filter(m=>m.type==='RESPONSE').length,0);
  assert.equal(f.sent.some(m=>m.type==='SAVE_RESULT'),false);
  f.bridge.receive(f.message('CONFIG_CHANGED',{config:{late:true}},'2')); assert.equal(f.changes.length,0);
});
test('unsupported messages, handshake timeout and fresh READY cannot revive an active binding',()=>{
  const f=fixture(); f.activate(); f.bridge.receive(f.message('SAVE_RULE',{}));
  assert.ok(f.diagnostics.includes('BRIDGE_MESSAGE_UNSUPPORTED'));
  f.bridge.receive(ready); assert.equal(f.bridge.state,'ERROR'); assert.ok(f.diagnostics.includes('PAGE_RELOADED'));
  const waiting=fixture(); for(const callback of waiting.timers.values()) callback(); assert.equal(waiting.bridge.state,'ERROR');
});
test('cancelling before the async microtask does not issue a new remote validation',async()=>{
  let calls=0; const f=fixture({supportedCapabilities:['config.validate'],validate:async()=>{calls++;return {valid:true};}}); f.activate();
  f.bridge.receive(f.message('REQUEST',{capability:'config.validate',config:f.bridge.snapshot().config},'0','before-call'));
  f.bridge.receive(f.message('CANCEL',{},'0','before-call'));
  await new Promise(resolve=>setImmediate(resolve)); assert.equal(calls,0);
});

test('an unavailable frame transport cannot prevent disposal or leave pending host requests',async()=>{
  const f=fixture();f.activate();const first=f.bridge.getConfig(),second=f.bridge.getConfig();
  const checks=Promise.all([assert.rejects(first,/PAGE_DISPOSED/),assert.rejects(second,/PAGE_DISPOSED/)]);
  f.bridge.send=()=>{throw new Error('frame already gone');};
  assert.doesNotThrow(()=>f.bridge.dispose());await checks;
  assert.equal(f.bridge.state,'DISPOSED');assert.equal(f.bridge.pending.size,0);
});
