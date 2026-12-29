import {exactFields,identity} from '../preview/wire-values.js';
import {currentManaged,lookupManaged,managedPath} from './managed-runs.js';

const rules={
  PRESSURE:'stage-planner-v1',REALTIME:'stage-planner-v1',WINDOW:'managed-window-timely-v1',
  ALARM:'managed-group-alarm-v1',POWER:'managed-power-integral-v1'
};
const digest=value=>typeof value==='string'&&/^sha256:[0-9a-f]{64}$/.test(value);
function check(ok){
  if(!ok)throw Object.assign(new Error(),{code:'RESPONSE_INVALID'});
}
const timeout={timeoutMillis:85000};

// 只读父运行的真实编译结果。规则名只用于核对，提交路径和编译指纹均取自控制端。
export async function runtimePlan(api,result,kind,signal){
  const {status,plan,running}=result;
  check(running&&status.instance==='RUNNING');
  const url='/api/control/spaces/'+identity(api.space)+'/point-rules/'+identity(plan.graphId)+'/runtime-plan';
  const view=await api.client.call(url,'GET',null,signal,timeout);
  exactFields(view,['rule','graphId','graphRevision','operationId','version','planFingerprint',
    'compiledFingerprint','partitionDigest','stages']);
  check(identity(view.rule)===rules[kind]&&identity(view.operationId)===status.operationId&&
    view.version===status.run.version&&view.graphId===plan.graphId&&view.graphRevision===plan.graphRevision&&
    view.planFingerprint===plan.planFingerprint&&digest(view.compiledFingerprint)&&digest(view.partitionDigest));
  check(Array.isArray(view.stages)&&view.stages.length>0&&view.stages.length<=32&&
    new Set(view.stages.map(s=>identity(s.stageId))).size===view.stages.length);
  for(const stage of view.stages){
    exactFields(stage,['stageId','partitions','keys']);
    check(Number.isSafeInteger(stage.partitions)&&stage.partitions>0&&Number.isSafeInteger(stage.keys)&&stage.keys>=0);
  }
  return view;
}

export async function managedState(api,view,signal){
  try{
    const state=await currentManaged(api,view.rule,view.operationId,signal);
    check(!state.interrupted&&(state.activeVersion===view.version||
      state.activeVersion===null&&state.revision==='0'&&state.allowedOperations.includes('START')));
    return state;
  }catch(e){
    // 首次签发前控制库可以没有运行行。已有请求号时由调用方优先查原决定，绝不据此重发。
    if(e.status===404&&e.code==='MANAGED_RUN_NOT_FOUND')return null;
    throw e;
  }
}

export async function startReceipt(api,view,request,signal){
  const result=await lookupManaged(api,view.rule,view.operationId,request,signal);
  check(result.operation==='START'&&result.requestedRevision==='0'&&result.requestedVersion===view.version);
  return result;
}

// 模式和原号由已签发的启动决定与通道授权共同限定。canStart 不是写许可。
export async function channelApproval(api,view,signal){
  const url=managedPath(api,view.rule,view.operationId)+'/channel/approval';
  const grant=await api.client.call(url,'GET',null,signal,timeout);
  exactFields(grant,['rule','run','graphId','graphRevision','version','compiledFingerprint','requestId','mode','canStart']);
  check(grant.rule===view.rule&&grant.run===view.operationId&&grant.graphId===view.graphId&&
    grant.graphRevision===view.graphRevision&&grant.version===view.version&&
    grant.compiledFingerprint===view.compiledFingerprint&&typeof grant.canStart==='boolean'&&
    (grant.mode==='CHANNEL'||grant.mode==='RESIDENT'&&view.rule===rules.PRESSURE));
  const receipt=await startReceipt(api,view,identity(grant.requestId),signal);
  check(receipt.accepted);
  return grant;
}

const phases={STARTING:'启动中',READY:'已就绪',DRAINING:'收尾中',COMPLETED:'已完成',
  STOPPING:'停止中',STOPPED:'已停止',FAILED:'失败'};
const deliveries={NOT_DELIVERED:'无交付确认',PENDING:'交付待处理',UNKNOWN:'交付结果未知',DELIVERED:'控制端已核实目标回执'};

function powerResult(value,grant){
  exactFields(value,['requestId','calculation','delivery','nextOffset','stages','values','late','effects']);
  check(value.requestId===grant.requestId&&value.calculation==='COMMITTED'&&Array.isArray(value.effects));
  const effects=value.effects;
  for(const row of effects){
    exactFields(row,['eventId','effectId','status']);
    check(identity(row.eventId)&&identity(row.effectId)&&['UNKNOWN','ACKNOWLEDGED','PENDING'].includes(row.status));
  }
  const expected=!effects.length?'NOT_DELIVERED':effects.some(e=>e.status==='UNKNOWN')?'UNKNOWN':
    effects.every(e=>e.status==='ACKNOWLEDGED')?'DELIVERED':'PENDING';
  check(expected===value.delivery);
  return '积分计算已提交 · '+deliveries[expected]+' · 效果 '+effects.length+' 项';
}

// 只展示通道响应明确包含的结论，不回显业务载荷，不从位点或父实例状态推断业务已接收。
function channelSummary(value,grant){
  check(Array.isArray(value.stages));
  if(grant.mode==='RESIDENT'){
    exactFields(value,['request','generation','phase','readyAt','observed','nextOffset','emptyPolls','stages','targets','point']);
    check(digest(value.request?.value)&&Number.isSafeInteger(value.generation)&&value.generation>0&&
      Object.hasOwn(phases,identity(value.phase))&&Array.isArray(value.targets));
    return '常驻通道第 '+value.generation+' 代 · '+phases[value.phase];
  }
  check(value.stages.length>0&&Array.isArray(value.values)&&Number.isSafeInteger(value.nextOffset)&&value.nextOffset>=0);
  if(grant.rule===rules.POWER)return powerResult(value,grant);
  check(digest(value.request?.value)&&Array.isArray(value.lanes));
  if(grant.rule===rules.WINDOW||grant.rule===rules.ALARM){
    check(Number.isSafeInteger(value.late)&&value.late>=0&&(grant.rule!==rules.ALARM||Array.isArray(value.alarms)));
    if(grant.rule===rules.ALARM)return '告警事件 '+value.alarms.length+' 项 · 已取得计数审计结果';
    return '已取得同窗均温审计结果 · 不外发';
  }
  check(Array.isArray(value.effects)&&Number.isSafeInteger(value.unresolved)&&value.unresolved>=0);
  return '已取得通道结果 · 未结 '+value.unresolved+' 项';
}

function channelPath(api,grant){
  return managedPath(api,grant.rule,grant.run)+(grant.mode==='RESIDENT'?'/channel/resident':'/channel');
}

export async function readChannel(api,grant,signal){
  const value=await api.client.call(channelPath(api,grant),'GET',null,signal,timeout);
  return channelSummary(value,grant);
}

// 推进是独立的空体命令，仅在用户确认后调用。网络异常、回执不符均由原通道 GET 查证。
export async function startChannel(api,grant){
  check(grant.canStart===true);
  const value=await api.client.call(channelPath(api,grant),'POST',null,undefined,timeout);
  return channelSummary(value,grant);
}
