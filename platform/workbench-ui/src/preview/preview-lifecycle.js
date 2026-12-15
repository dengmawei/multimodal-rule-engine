import {copyWireValue,identity,revision} from './wire-values.js';

/** Browser view coordination only; CLOSED always comes from the authoritative service response. */
export class PreviewLifecycle {
  constructor({api,spaceId,onChange=(_state)=>{},onInvalidate=()=>{},id=()=>crypto.randomUUID()}) {
    this.api=api; this.spaceId=identity(spaceId); this.onChange=onChange; this.onInvalidate=onInvalidate; this.id=id;
    this.attempt=null; this.ticket=0; this.polling=false;
    this.state={phase:'EMPTY',session:null,item:null,descriptor:null,draft:{},error:null,closures:[]};
  }
  publish(change) { this.state={...this.state,...change}; this.onChange(this.state); }
  closure(attempt,phase,error=null) {
    const item={requestId:attempt.requestId,sessionId:attempt.session?.sessionId??null,phase,error};
    const existing=this.state.closures.filter(row=>row.requestId!==attempt.requestId);
    const rows=[...existing,item],pending=rows.filter(row=>row.phase!=='CLOSED');
    const history=rows.filter(row=>row.phase==='CLOSED').slice(-Math.max(1,32-pending.length));
    this.publish({closures:[...pending,...history]});
  }
  async retire(attempt) {
    if(!attempt) return;
    this.closure(attempt,'UNKNOWN');
    if(attempt.pending && !attempt.session) return; // Late completion still owns this captured attempt.
    try {
      if(!attempt.session) attempt.session=await this.api.queryRequest(this.spaceId,attempt.requestId);
      const response=await this.api.closeSession(this.spaceId,attempt.session.sessionId);
      this.closure(attempt,response.phase==='CLOSED'?'CLOSED':'CLOSING');
    } catch(error) { this.closure(attempt,'UNKNOWN',error.code??error.message??'CLOSE_RESULT_UNKNOWN'); }
  }
  async open(item,descriptor,{preserveDraft=false,initialDraft={}}={}) {
    // A lost create response retains its original identity. Repeated clicks on that same
    // binding query/retry the same request instead of filling the page with unknowable requests.
    const unresolved=this.attempt;
    if(unresolved&&!unresolved.session&&!unresolved.pending&&unresolved.item.packageDigest===item.packageDigest
        &&unresolved.item.catalogGeneration===item.catalogGeneration) {
      await this.resolveUnknown({prepare:true,retryCreate:true});return;
    }
    if(this.state.closures.filter(row=>row.phase!=='CLOSED').length>=30) { this.publish({error:'PREVIEW_CLOSURE_LIMIT'}); return; }
    const ticket=++this.ticket,previous=this.attempt; this.attempt=null; this.onInvalidate();
    this.publish({phase:'OPENING',session:null,item:{...item},descriptor,
      draft:copyWireValue(preserveDraft?this.state.draft:initialDraft),error:null});
    await this.retire(previous); if(ticket!==this.ticket) return;
    if(descriptor?.frontend?.mode!=='iframe'||descriptor.frontend.previewContextProfile!=='PACKAGE_PREVIEW_V1') {
      this.publish({phase:'FAILED',error:'PREVIEW_PROFILE_REQUIRED'}); return;
    }
    const attempt={requestId:this.id(),item:{...item},session:null,pending:true}; this.attempt=attempt;
    try {
      const session=await this.api.createSession(this.spaceId,{requestId:attempt.requestId,packageDigest:item.packageDigest,expectedGeneration:item.catalogGeneration});
      attempt.session=session; attempt.pending=false;
      if(ticket!==this.ticket) { await this.retire(attempt); return; }
      await this.accept(attempt,session);
    } catch(error) {
      attempt.pending=false;
      if(ticket!==this.ticket) { await this.retire(attempt); return; }
      if(error.status===401||error.status===403) {
        this.attempt=null;this.publish({phase:'FAILED',error:error.code??'REQUEST_REJECTED',session:null});return;
      }
      this.publish({phase:'UNKNOWN',error:error.code??error.message??'RESULT_UNKNOWN',session:null});
    }
  }
  async accept(attempt,session) {
    if(session.spaceId!==this.spaceId||session.packageDigest!==attempt.item.packageDigest||session.requestId!==attempt.requestId
        ||session.catalogGeneration!==attempt.item.catalogGeneration) throw new Error('PREVIEW_BINDING_MISMATCH');
    if(attempt.session && attempt.session.sessionId!==session.sessionId) throw new Error('PREVIEW_BINDING_MISMATCH');
    const current=this.state.session;
    if(current?.sessionId===session.sessionId&&revision(session.sessionRevision)<revision(current.sessionRevision)) return;
    attempt.session=session;
    const expired=revision(session.deadlineMillis)<=BigInt(Date.now());
    const ready=session.phase==='ACTIVE'&&session.resourceAccess==='READY'&&!expired;
    if(ready&&attempt.retired) { await this.reload();return; }
    if(!ready&&attempt.shown) attempt.retired=true;
    if(ready)attempt.shown=true;
    if(!ready) this.onInvalidate();
    this.publish({session,phase:ready?'READY':session.phase==='CLOSED'?'CLOSED':session.phase==='CLOSING'?'CLOSING':'UNKNOWN',error:expired?'PREVIEW_EXPIRED':session.pendingCode??null});
  }
  async resolveUnknown({prepare=false,retryCreate=false}={}) {
    const attempt=this.attempt,ticket=this.ticket; if(!attempt||attempt.pending) return;
    if(attempt.retired){await this.reload();return;}
    try {
      let found;
      try{found=await this.api.queryRequest(this.spaceId,attempt.requestId);}
      catch(error){
        if(!retryCreate||error.status!==404)throw error;
        found=await this.api.createSession(this.spaceId,{requestId:attempt.requestId,packageDigest:attempt.item.packageDigest,expectedGeneration:attempt.item.catalogGeneration});
      }
      if(ticket!==this.ticket) { attempt.session=found; await this.retire(attempt); return; }
      const session=prepare&&found.phase==='PREPARING'?await this.api.prepareSession(this.spaceId,found.sessionId):found;
      if(ticket!==this.ticket) { attempt.session=session; await this.retire(attempt); return; }
      await this.accept(attempt,session);
    } catch(error) { if(ticket===this.ticket) {if(attempt.shown)attempt.retired=true;this.onInvalidate();this.publish({phase:'UNKNOWN',error:error.code??error.message??'RESULT_UNKNOWN'});} }
  }
  async refresh() {
    if(this.polling) return; this.polling=true;
    const attempt=this.attempt,ticket=this.ticket;
    try {
      if(attempt?.session) {
        try {
          const session=await this.api.querySession(this.spaceId,attempt.session.sessionId);
          if(ticket===this.ticket) await this.accept(attempt,session);
        } catch(error) {
          if(ticket===this.ticket) {if(attempt.shown)attempt.retired=true;this.onInvalidate();this.publish({phase:'UNKNOWN',error:error.code??error.message??'RESULT_UNKNOWN'});}
        }
      }
      for(const row of this.state.closures.filter(row=>row.phase!=='CLOSED').slice(0,8)) {
        try {
          const session=row.sessionId?await this.api.querySession(this.spaceId,row.sessionId):await this.api.queryRequest(this.spaceId,row.requestId);
          if(session.phase==='CLOSED'||session.phase==='CLOSING') this.closure({requestId:row.requestId,session},session.phase);
          else await this.retire({requestId:row.requestId,session,pending:false});
        } catch {
          // Rotate inspected failures so a bounded batch cannot starve later real closures.
          const remaining=this.state.closures.filter(item=>item.requestId!==row.requestId);
          this.publish({closures:[...remaining,row]});
        }
      }
    } catch(error) {
      if(ticket===this.ticket) { if(attempt?.shown)attempt.retired=true;this.onInvalidate(); this.publish({phase:'UNKNOWN',error:error.code??error.message??'RESULT_UNKNOWN'}); }
    } finally { this.polling=false; }
  }
  stage(config) {
    if(this.state.session&&revision(this.state.session.deadlineMillis)<=BigInt(Date.now())) {
      this.onInvalidate();this.publish({phase:'UNKNOWN',error:'PREVIEW_EXPIRED'});throw new Error('PREVIEW_EXPIRED');
    }
    if(this.state.phase!=='READY'||this.state.session?.readOnly) throw new Error('PREVIEW_READ_ONLY');
    this.publish({draft:copyWireValue(config)});
  }
  async reload() { if(this.state.item) await this.open(this.state.item,this.state.descriptor,{preserveDraft:true}); }
  async close() {
    ++this.ticket; const attempt=this.attempt; this.attempt=null; this.onInvalidate();
    this.publish({phase:'CLOSING',session:null}); await this.retire(attempt);
    if(!this.attempt) this.publish({phase:this.state.closures.every(row=>row.phase==='CLOSED')?'CLOSED':'CLOSING'});
  }
}
