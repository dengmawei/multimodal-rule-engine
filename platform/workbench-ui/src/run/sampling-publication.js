import {GraphApi} from '../api/graph-api.js';
import {identity,revision,exactFields} from '../preview/wire-values.js';

function check(condition){
  if(!condition)throw new Error('SAMPLING_EVIDENCE_INVALID');
}

function matches(plan,version){
  return version?.graphRevision===plan.graphRevision&&version.planFingerprint===plan.planFingerprint;
}

// 原请求只按授权修订和计划指纹查证。发布决定可能保留已有运行，不能将其当作启动决定。
export function samplingReceipt(plan,id,receipt){
  exactFields(receipt,['graphId','graphRevision','planFingerprint','action','requestId','controlRevision',
    'phase','reason','revision','instance','effectiveOperation']);
  check(receipt.graphId===plan.graphId&&matches(plan,receipt)&&receipt.requestId===id);
  const {action,phase,instance,effectiveOperation,reason}=receipt;
  const base=revision(receipt.controlRevision);
  check(['PUBLISH','START'].includes(action));
  if(phase==='CONFIRMED'){
    check(reason===null&&revision(receipt.revision)===base+1n);
    if(action==='START')check(instance==='RUNNING');
    check(['IDLE','RUNNING','PAUSED','STOPPED'].includes(instance));
    if(instance==='IDLE')check(effectiveOperation===null);
    else identity(effectiveOperation);
  }else{
    check(phase==='PENDING'&&reason===null||phase==='REJECTED'&&identity(reason));
    check(instance===null&&receipt.revision===null&&effectiveOperation===null);
  }
  return receipt;
}

export async function readSampling(api,graph,rev,request,signal){
  identity(graph);
  revision(rev);
  if(request)identity(request);
  const space=identity(api.space);
  const path='/api/workbench/spaces/'+space+'/graphs/'+graph+'/revisions/'+rev+'/scenario-publication';
  const plan=await api.client.call(path,'GET',null,signal,{timeoutMillis:85000});
  exactFields(plan,['graphId','graphRevision','planFingerprint']);
  check(plan.graphId===graph&&plan.graphRevision===rev&&typeof plan.planFingerprint==='string'&&
    /^sha256:[0-9a-f]{64}$/.test(plan.planFingerprint));

  // 此接口只重建受批计划，保存稿仍为 PARTIAL。不得补写草稿或通过受管运行接口代办。
  const receipt=request?samplingReceipt(plan,request,await api.client.call(
    '/api/control/spaces/'+space+'/point-rules/'+graph+'/commands/'+request,'GET',null,signal)):null;
  const status=await new GraphApi(api.client,space).samplingVersions(graph,signal);
  if(receipt?.phase==='CONFIRMED')check(revision(status.controlRevision)>=revision(receipt.revision));
  return {plan,receipt,status,published:matches(plan,status.published),running:matches(plan,status.run)};
}

// 仅在当前总览可见且版本、修订和原运行均一致时定位，换版和旧请求不能跳到新的实例。
export function locateSampling(result,rows){
  if(!result?.running)return;
  const {plan,status,receipt}=result;
  if(receipt&&(receipt.phase!=='CONFIRMED'||receipt.action==='START'&&
    receipt.effectiveOperation!==status.operationId))return;
  return rows.find(row=>!row.eventExpired&&row.graphId===plan.graphId&&matches(plan,row)&&
    row.operationId===status.operationId&&row.groupId===status.run.groupId&&
    row.version===status.run.version&&row.controlRevision===status.controlRevision&&
    row.ownerEpoch===status.ownerEpoch&&row.instance===status.instance);
}
