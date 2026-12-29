import {exactFields,identity,revision} from '../preview/wire-values.js';

export const operations=Object.freeze({START:'启动',MOVE:'同版搬移',SWITCH:'换版',ROLLBACK:'回退',REVOKE:'紧急撤权'});
function check(condition){
  if(!condition)throw new Error('MANAGED_RESPONSE_INVALID');
}
function counter(value){
  const n=revision(value);
  check(n<=9223372036854775807n);
  return n;
}
function unique(list,key){
  check(Array.isArray(list)&&new Set(list.map(key)).size===list.length);
}
function operation(name){
  check(Object.hasOwn(operations,identity(name)));
  return name;
}
export function managedPath(api,rule,run){
  return '/api/control/spaces/'+identity(api.space)+'/rules/'+identity(rule)+'/managed-runs/'+identity(run);
}

// 接管原点只有继承序号和当时未结责任。不能从序号推导实时提交头、通道进度或交付许可。
function status(value){
  exactFields(value,['revision','activeVersion','interrupted','origins','allowedOperations']);
  const current=counter(value.revision);
  check(typeof value.interrupted==='boolean');
  unique(value.allowedOperations,operation);
  unique(value.origins,p=>JSON.stringify([identity(p.stage),identity(p.partition)]));
  const active=value.activeVersion!==null;
  if(active)identity(value.activeVersion);
  check(active===(value.origins.length>0));
  check(value.allowedOperations.every(op=>!value.interrupted&&(op==='START')!==active));
  for(const p of value.origins){
    exactFields(p,['stage','partition','epoch','inheritedSequence','activeAlarms','openWindows',
      'pendingDelivery','pendingHandoff']);
    check(counter(p.epoch)>0n&&counter(p.epoch)<=current);
    counter(p.inheritedSequence);
    unique(p.activeAlarms,identity);
    unique(p.openWindows,identity);
    check(typeof p.pendingHandoff==='boolean'&&typeof p.pendingDelivery==='boolean');
  }
  return value;
}

function receipt(value,request,original){
  exactFields(value,['requestId','operation','requestedRevision','requestedVersion','result','atDecision']);
  check(value.requestId===request);
  const action=operation(value.operation),base=counter(value.requestedRevision);
  const revoke=action==='REVOKE';
  if(revoke)check(value.requestedVersion===null);
  else identity(value.requestedVersion);
  if(original)check(action===original.operation&&value.requestedVersion===original.version&&
    value.requestedRevision===original.revision);
  const at=status(value.atDecision);
  check(!at.allowedOperations.length&&typeof value.result==='string'&&value.result.length>0);
  const accepted=value.result===(revoke?'INTERRUPTED':action);
  if(accepted){
    check(counter(at.revision)===base+1n&&at.interrupted===revoke);
    if(!revoke)check(at.activeVersion===value.requestedVersion);
  }else check(!Object.hasOwn(operations,value.result)&&value.result!=='INTERRUPTED');
  return {...value,accepted};
}

export async function currentManaged(api,rule,run,signal){
  return status(await api.client.call(managedPath(api,rule,run),'GET',null,signal));
}

export async function lookupManaged(api,rule,run,request,signal){
  const url=managedPath(api,rule,run)+'/commands/'+identity(request);
  return receipt(await api.client.call(url,'GET',null,signal),request);
}

// 只消费宿主提供的原意向。查询页不从输入框、allowedOperations 或旧运行摘要生成确认。
// 每次确认只发送一次。响应丢失时保留请求身份，后续只能 GET 原意向，不能重发或改号。
export function managedConfirmation(api,prepared){
  exactFields(prepared,['space','rule','run','request','revision','operation','version','fingerprint']);
  const {space,rule,run,request,revision,operation:action,version,fingerprint}=prepared;
  const url=managedPath(api,rule,run)+'/commands/'+identity(request);
  check(space===api.space);
  counter(revision);
  if(operation(action)==='REVOKE')check(version===null&&fingerprint===null);
  else {
    identity(version);
    check(typeof fingerprint==='string'&&/^sha256:[a-f0-9]{64}$/.test(fingerprint));
  }
  const body=Object.freeze({revision,operation:action,version,fingerprint,confirmed:true});
  let sent=false;
  return async confirmed=>{
    check(confirmed===true&&!sent);
    sent=true;
    try{
      return receipt(await api.client.call(url,'POST',body,undefined,{timeoutMillis:85000}),request,body);
    }catch(e){
      if(e.status===409&&e.code==='RUN_PREPARATION_REQUIRED')return {blocked:true,request};
      if([401,403].includes(e.status))throw e;
      return {unknown:true,request};
    }
  };
}
