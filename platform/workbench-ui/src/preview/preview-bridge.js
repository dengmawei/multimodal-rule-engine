import {copyWireValue,canonicalWireValue,exactFields,revision,identity} from './wire-values.js';

const envelopeFields=['bridgeVersion','sessionId','pageInstanceId','nodeId','packageDigest','type','requestId','editRevision','contextRevision','payload'];
const bindingFields=['sessionId','pageInstanceId','nodeId','packageDigest'];

/** Caller must apply the origin+WindowProxy gate first. No runtime or graph-save authority. */
export class PreviewBridge {
  constructor({binding,initialConfig={},readOnly=false,requestedCapabilities=[],supportedCapabilities=[],send,
    validate=undefined,onChange=(_snapshot)=>{},onState=(_state)=>{},onDiagnostic=(_code)=>{},id=()=>crypto.randomUUID(),
    schedule=(fn,ms)=>setTimeout(fn,ms),unschedule=timer=>clearTimeout(timer)}) {
    for(const key of ['sessionId','pageInstanceId','nodeId','spaceId']) identity(binding[key]);
    if(!/^sha256:[0-9a-f]{64}$/.test(binding.packageDigest)) throw new Error('BRIDGE_DIGEST_INVALID');
    this.binding=Object.freeze({...binding}); this.config=copyWireValue(initialConfig);
    this.editRevision='0'; this.contextRevision='0'; this.readOnly=!!readOnly;
    this.requested=new Set(requestedCapabilities.map(identity)); this.supported=new Set(supportedCapabilities.map(identity));
    this.capabilities=[]; this.send=send; this.validate=validate; this.onChange=onChange; this.onState=onState;
    this.onDiagnostic=onDiagnostic; this.id=id; this.schedule=schedule; this.unschedule=unschedule;
    this.pending=new Map(); this.completed=new Map(); this.state='WAIT_READY';
    this.handshakeTimer=this.schedule(()=>this.fail('BRIDGE_HANDSHAKE_TIMEOUT'),30000); this.onState(this.state);
  }
  snapshot() { return {config:copyWireValue(this.config),editRevision:this.editRevision,contextRevision:this.contextRevision,readOnly:this.readOnly}; }
  emit(type,payload,requestId=this.id()) {
    const {sessionId,pageInstanceId,nodeId,packageDigest}=this.binding;
    const message={bridgeVersion:'1',sessionId,pageInstanceId,nodeId,packageDigest,type,requestId,
      editRevision:this.editRevision,contextRevision:this.contextRevision,payload:copyWireValue(payload)};
    this.send(message); return message;
  }
  transition(state) { this.state=state; this.onState(state); }
  fail(code) {
    if(['ERROR','DISPOSED'].includes(this.state)) return;
    this.unschedule(this.handshakeTimer); this.cancelPending(code,true); this.transition('ERROR'); this.onDiagnostic(code);
  }
  receive(raw) {
    if(['ERROR','DISPOSED'].includes(this.state)) return;
    try {
      const message=copyWireValue(raw);
      if(message.type==='READY') return this.ready(message);
      exactFields(message,envelopeFields); identity(message.requestId); revision(message.editRevision); revision(message.contextRevision);
      if(message.bridgeVersion!=='1' || bindingFields.some(key=>message[key]!==this.binding[key])) throw new Error('STALE_PAGE_BINDING');
      if(message.contextRevision!==this.contextRevision) throw new Error('STALE_CONTEXT');
      if(this.state==='WAIT_ACK') {
        if(message.type!=='INIT_ACK' || message.requestId!==this.init.requestId || message.editRevision!=='0') throw new Error('BRIDGE_HANDSHAKE_INVALID');
        exactFields(message.payload,[]); this.unschedule(this.handshakeTimer); this.transition('ACTIVE'); return;
      }
      if(this.state!=='ACTIVE') throw new Error('BRIDGE_NOT_ACTIVE');
      switch(message.type) {
        case 'CONFIG_CHANGED':
          exactFields(message.payload,['config']); this.acceptConfig(message,false); this.emit('CONFIG_ACCEPTED',{status:'STAGED'},message.requestId); break;
        case 'CONFIG_RESULT': this.configResult(message); break;
        case 'REQUEST': this.request(message); break;
        case 'CANCEL':
          exactFields(message.payload,[],['reason']); this.cancel(message.requestId,'PAGE_CANCELLED'); break;
        case 'DISPOSED': exactFields(message.payload,[]); break;
        default: throw new Error('BRIDGE_MESSAGE_UNSUPPORTED');
      }
    } catch(error) { this.onDiagnostic(error instanceof Error ? error.message : 'BRIDGE_MESSAGE_INVALID'); }
  }
  ready(message) {
    exactFields(message,['type','payload']); exactFields(message.payload,['bridgeVersions','requiredCapabilities','optionalCapabilities']);
    const {bridgeVersions,requiredCapabilities,optionalCapabilities}=message.payload;
    for(const list of [bridgeVersions,requiredCapabilities,optionalCapabilities]) {
      if(!Array.isArray(list)||list.length>32||new Set(list).size!==list.length) throw new Error('BRIDGE_SHAPE_INVALID'); list.forEach(identity);
    }
    if(this.state==='ACTIVE') return this.fail('PAGE_RELOADED');
    if(this.state==='WAIT_ACK') {
      if(canonicalWireValue(message)!==this.readyKey) return this.fail('BRIDGE_HANDSHAKE_CHANGED');
      this.send(this.init); return;
    }
    if(!bridgeVersions.includes('1')) return this.fail('BRIDGE_VERSION_UNSUPPORTED');
    const granted=cap=>this.requested.has(cap)&&this.supported.has(cap)&&(cap!=='config.validate'||typeof this.validate==='function');
    if(requiredCapabilities.some(cap=>!granted(cap))) return this.fail('BRIDGE_CAPABILITY_UNAVAILABLE');
    this.capabilities=[...new Set([...requiredCapabilities,...optionalCapabilities].filter(granted))];
    // 资源下载与页面应答各有上限，重复 READY 不延长期限。
    this.unschedule(this.handshakeTimer);
    this.handshakeTimer=this.schedule(()=>this.fail('BRIDGE_HANDSHAKE_TIMEOUT'),10000);
    this.readyKey=canonicalWireValue(message); this.transition('WAIT_ACK');
    this.init=this.emit('INIT',{config:this.config,context:{...this.binding,contextKind:'PACKAGE_PREVIEW',editRevision:this.editRevision,
      contextRevision:this.contextRevision,persistedGraphRevision:null,readOnly:this.readOnly,capabilities:this.capabilities}});
  }
  acceptConfig(message,fromQuery) {
    const old=revision(this.editRevision),next=revision(message.editRevision),config=copyWireValue(message.payload.config);
    if(next<old) throw new Error(fromQuery ? 'STALE_SNAPSHOT' : 'STALE_EDIT');
    if(this.readOnly && (!fromQuery || canonicalWireValue(config)!==canonicalWireValue(this.config))) throw new Error('PREVIEW_READ_ONLY');
    if(next===old) { if(canonicalWireValue(config)!==canonicalWireValue(this.config)) throw new Error('EDIT_REVISION_CONFLICT'); return; }
    this.config=config; this.editRevision=message.editRevision; this.cancelPending('STALE_EDIT',false);
    this.onChange(this.snapshot());
  }
  getConfig() {
    if(this.state!=='ACTIVE') return Promise.reject(new Error('BRIDGE_NOT_ACTIVE'));
    if(this.pending.size>=8) return Promise.reject(new Error('BRIDGE_REQUEST_LIMIT'));
    const requestId=this.id();
    return new Promise((resolve,reject)=>{
      const timer=this.schedule(()=>this.cancel(requestId,'BRIDGE_REQUEST_TIMEOUT'),10000);
      this.pending.set(requestId,{kind:'get',resolve,reject,timer}); this.emit('GET_CONFIG',{},requestId);
    });
  }
  configResult(message) {
    exactFields(message.payload,['config']); const pending=this.pending.get(message.requestId);
    if(!pending || pending.kind!=='get') throw new Error('BRIDGE_REQUEST_UNKNOWN');
    this.pending.delete(message.requestId); this.unschedule(pending.timer);
    try { this.acceptConfig(message,true); pending.resolve(this.snapshot()); }
    catch(error) { pending.reject(error); this.onDiagnostic(error.message); }
  }
  request(message) {
    exactFields(message.payload,['capability','config']);
    const key=canonicalWireValue(message),previous=this.pending.get(message.requestId)??this.completed.get(message.requestId);
    if(previous) {
      if(previous.key!==key) throw new Error('BRIDGE_REQUEST_CONFLICT');
      if(previous.response) this.send(previous.response); return;
    }
    if(this.pending.size>=8) throw new Error('BRIDGE_REQUEST_LIMIT');
    if(message.editRevision!==this.editRevision || canonicalWireValue(message.payload.config)!==canonicalWireValue(this.config)) throw new Error('STALE_SNAPSHOT');
    if(message.payload.capability!=='config.validate'||!this.capabilities.includes('config.validate')) throw new Error('BRIDGE_CAPABILITY_UNAVAILABLE');
    const pending={kind:'validate',key,controller:new AbortController(),edit:this.editRevision,context:this.contextRevision,snapshot:this.snapshot()};
    pending.timer=this.schedule(()=>this.cancel(message.requestId,'BRIDGE_REQUEST_TIMEOUT'),15000);
    this.pending.set(message.requestId,pending);
    Promise.resolve().then(()=>{
      if(this.state!=='ACTIVE'||this.pending.get(message.requestId)!==pending||pending.controller.signal.aborted) return;
      return this.validate(pending.snapshot,{signal:pending.controller.signal,requestId:message.requestId});
    })
      .then(value=>this.finishRequest(message.requestId,pending,{ok:true,result:copyWireValue(value)}),
        ()=>this.finishRequest(message.requestId,pending,{ok:false,error:{code:'CONFIG_VALIDATION_UNAVAILABLE'}}))
      .catch(()=>this.finishRequest(message.requestId,pending,{ok:false,error:{code:'BRIDGE_RESULT_INVALID'}}));
  }
  finishRequest(requestId,pending,payload) {
    if(this.state!=='ACTIVE'||this.pending.get(requestId)!==pending||this.editRevision!==pending.edit||this.contextRevision!==pending.context) return;
    this.pending.delete(requestId); this.unschedule(pending.timer);
    const response=this.emit('RESPONSE',payload,requestId); this.completed.set(requestId,{key:pending.key,response});
    if(this.completed.size>128) this.completed.delete(this.completed.keys().next().value);
  }
  cancel(requestId,reason) {
    const pending=this.pending.get(requestId); if(!pending) return;
    this.pending.delete(requestId); this.unschedule(pending.timer); pending.controller?.abort(); pending.reject?.(new Error(reason));
    if(this.state==='ACTIVE') {
      try {this.emit('CANCEL',{reason},requestId);} catch {this.onDiagnostic('BRIDGE_SEND_FAILED');}
    }
  }
  cancelPending(reason,all) {
    for(const [id,pending] of this.pending) if(all||pending.kind==='validate') this.cancel(id,reason);
    this.completed.clear();
  }
  setReadOnly(readOnly) {
    if(this.state!=='ACTIVE'||this.readOnly===!!readOnly) return;
    this.readOnly=!!readOnly; this.contextRevision=(revision(this.contextRevision)+1n).toString();
    this.cancelPending('STALE_CONTEXT',true); this.emit('CONTEXT_CHANGED',{readOnly:this.readOnly});
  }
  dispose() {
    if(this.state==='DISPOSED') return;
    this.unschedule(this.handshakeTimer); this.cancelPending('PAGE_DISPOSED',true);
    try { if(this.state==='ACTIVE') this.emit('DISPOSE',{}); }
    catch {this.onDiagnostic('BRIDGE_SEND_FAILED');}
    finally { this.transition('DISPOSED'); }
  }
}
