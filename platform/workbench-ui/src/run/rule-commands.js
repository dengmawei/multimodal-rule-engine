import {computed,onBeforeUnmount,shallowReactive,shallowRef,watch} from 'vue';
import {createCommand} from '../shared/command.js';
import {useWorkspace} from '../shell/workspace.js';
import {identity,revision} from '../preview/wire-values.js';
import {actions,transfers,reachedCutover} from './diagnostics.js';

const sessions=new WeakMap();
const finished=record=>['CONFIRMED','REJECTED'].includes(record?.command.state.phase);

// 只保存查证身份，不保存凭据、授权、成员或可重放的提交回调。刷新后按原账户重新核权。
export function parsePending(raw,graph,operation){
  const {intent,destination,prior}=JSON.parse(raw);
  identity(intent.requestId);
  revision(intent.controlRevision);
  if(operation){
    if(!Object.hasOwn(actions,intent.action)||intent.operationId!==operation)throw new Error('INVALID_COMMAND');
    identity(intent.runScope);
    identity(intent.version);
    revision(intent.ownerEpoch);
    if(Object.hasOwn(transfers,intent.action))identity(destination);
  }else{
    if(!['PUBLISH','START'].includes(intent.action)||intent.graphId!==graph||
        !/^sha256:[a-f0-9]{64}$/.test(intent.planFingerprint))throw new Error('INVALID_COMMAND');
    revision(intent.graphRevision);
    if(intent.action==='PUBLISH'){
      if(!['IDLE','RUNNING','PAUSED','STOPPED'].includes(prior.instance))throw new Error('INVALID_COMMAND');
      if(prior.instance!=='IDLE')identity(prior.operationId);
    }
  }
  return {intent:Object.freeze(intent),destination,prior};
}

// 同一空间会话中，规则详情和运维页共享在途请求。准备中的确认仅属于当前视图。
export function useRuleCommands(api,graph,operation){
  const {signal,space,access,client}=useWorkspace();
  if(!sessions.has(signal))sessions.set(signal,{submitted:shallowReactive(new Map()),cuts:shallowReactive(new Map())});
  const {submitted,cuts}=sessions.get(signal);
  const ready=shallowRef(null);
  const storageWarning=shallowRef(false);
  const graphId=computed(graph);
  const operationId=computed(operation);
  const key=op=>JSON.stringify(['gewu.ruleCommand',client.base,space,access.actorId,graphId.value,op??null]);
  const keys=computed(()=>graphId.value?[key(null),...(operationId.value?[key(operationId.value)]:[])]:[]);
  const current=computed(()=>keys.value.map(k=>submitted.get(k)).find(Boolean)??ready.value);
  const terminal=computed(()=>finished(current.value));

  function attach(record,allowed=null){
    const {intent,destination,prior}=record;
    const id=key(intent.operationId);
    let generation=0,cutover;
    async function send(verify){
      const ticket=++generation;
      const result=await api.command(intent,verify,destination,prior);
      if(ticket===generation)cutover=result?.cutover;
      return result;
    }
    const command=createCommand({
      requestId:intent.requestId,signal,timeoutMs:85000,unconfirmed:!allowed,
      submit:()=>{
        if(!allowed?.()||current.value!==entry||signal.aborted)return null;
        try{sessionStorage.setItem(id,JSON.stringify({intent,destination,prior}));}
        catch{storageWarning.value=true;}
        submitted.set(id,entry);
        ready.value=null;
        return send(false);
      },
      verify:()=>send(true)
    });
    const entry={...record,id,command};
    // 离开页面后原请求仍可结算。会话中断或查证失败保留查证身份。
    const stop=watch(()=>command.state.phase,phase=>{
      if(phase==='EXPIRED'||finished(entry))stop();
      if(!finished(entry))return;
      if(phase==='CONFIRMED'&&cutover)cuts.set(id,cutover);
      try{sessionStorage.removeItem(id);}catch{storageWarning.value=true;}
    },{flush:'sync'});
    if(allowed)ready.value=entry;
    else submitted.set(id,entry);
  }
  function clear(){
    const entry=current.value;
    if(!entry||!(entry===ready.value||finished(entry)))return;
    if(entry===ready.value)ready.value=null;
    else submitted.delete(entry.id);
    entry.command.dispose();
  }
  function cancelReady(){
    ready.value?.command.dispose();
    ready.value=null;
  }
  watch(keys,ids=>{
    cancelReady();
    for(const [i,id] of ids.entries()){
      if(submitted.has(id))continue;
      try{
        const raw=sessionStorage.getItem(id);
        if(raw)attach(parsePending(raw,graph(),i?operation():null));
      }catch{storageWarning.value=true;}
    }
  },{immediate:true,flush:'sync'});
  onBeforeUnmount(cancelReady);
  // 只在本空间会话共享已确认的下界，结束核对不应放行尚未追上的观测。
  const caughtUp=row=>reachedCutover(row,cuts.get(key(row?.operationId)));
  return {current,terminal,clear,storageWarning,caughtUp,prepare(record,allowed){
    if(!current.value&&!signal.aborted)attach(record,allowed);
  }};
}
