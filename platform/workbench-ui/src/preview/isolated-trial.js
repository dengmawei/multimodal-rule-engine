import {canonicalWireValue, copyWireValue, exactFields, identity, revision} from './wire-values.js';
import {unpack} from '../shared/window-evidence.js';

const fields=(row,keys)=>exactFields(row,keys.split(' '));
const millis=n=>Number.isSafeInteger(n)&&n>=0;
const text=value=>typeof value==='string'&&value.trim().length>0;
const same=(a,b)=>canonicalWireValue(a)===canonicalWireValue(b);
function check(ok){
  if(!ok)throw new Error('INVALID_TRIAL');
}

function port(value){
  fields(value,'nodeId portId');
  identity(value.nodeId);
  identity(value.portId);
}

// 画布负责读取授权修订，候选必须与这一次预览和本地编辑序号同时吻合。
export function explainPlan(message,{graph,previewId,editSequence}){
  const data=unpack(message,'plan');
  fields(data,'previewId editSequence plan scope requiredCapabilities explanation');
  fields(data.plan,'graph planFingerprint packageDigest resourceSnapshotId');
  fields(graph,'spaceId graphId graphRevision');
  identity(graph.spaceId);
  identity(graph.graphId);
  revision(graph.graphRevision);
  identity(data.scope);
  identity(data.plan.resourceSnapshotId);
  check(data.previewId===identity(previewId)&&millis(editSequence)&&editSequence===data.editSequence
    &&same(data.plan.graph,graph)&&text(data.explanation)
    &&Array.isArray(data.requiredCapabilities)&&data.requiredCapabilities.length
    &&data.requiredCapabilities.every(text));
  for(const digest of [data.plan.planFingerprint,data.plan.packageDigest])
    check(typeof digest==='string'&&/^sha256:[0-9a-f]{64}$/.test(digest));
  return data;
}

export function readCandidate({base,analysis,preview,plan,sources}){
  const graph={spaceId:base.space,graphId:base.graphId,graphRevision:base.revision};
  const {previewId,draft}=unpack(preview,'preview');
  const data=explainPlan(plan,{graph,previewId,editSequence:base.localRevision});
  check(analysis?.status==='VALID'&&analysis.plan?.planFingerprint===data.plan.planFingerprint
    &&draft.editSequence===base.localRevision&&same(graph,draft.graph));
  return projectPlan(data,draft,sources);
}

export function projectPlan(data,draft,sources){
  check(Array.isArray(draft.inputs)&&draft.inputs.length&&Array.isArray(draft.downstream)&&Array.isArray(sources));
  port(draft.output);
  draft.downstream.forEach(port);
  const points=new Set();
  for(const input of draft.inputs){
    identity(input.deviceId);
    identity(input.businessPointId);
    check(text(input.fieldPath)&&text(input.type)&&text(input.unit)&&!points.has(input.businessPointId));
    points.add(input.businessPointId);
    port(input.from);
    port(input.to);
  }
  const trusted=[];
  const seen=new Set();
  for(const source of sources){
    fields(source,'sourceId trusted');
    check(!seen.has(identity(source.sourceId))&&typeof source.trusted==='boolean');
    seen.add(source.sourceId);
    if(source.trusted)trusted.push(source.sourceId);
  }
  return copyWireValue({...data,inputs:draft.inputs,output:draft.output,downstream:draft.downstream,trusted});
}

// 时钟按接管顺序前进。采样时刻允许乱序，来源的可信进度各自单调，重启不清空进度。
export function inspectScript(steps,candidate){
  const progress=new Map();
  let clock=0;
  check(Array.isArray(steps)&&steps.length<=256);
  for(const step of steps){
    const {kind,at}=step;
    check(millis(at)&&at>=clock);
    clock=at;
    if(kind==='sample'){
      exactFields(step,['kind','at','point','sampled','value'],['received']);
      check(candidate.inputs.some(input=>(input.sourceId??input.businessPointId)===step.point)&&millis(step.sampled)
        &&(step.received===undefined||(millis(step.received)&&step.received<=at))
        &&(step.value===null||Number.isFinite(step.value)));
    }else if(kind==='progress'||kind==='cutoff'){
      fields(step,'kind at source through');
      const sources=kind==='progress'?candidate.trusted:candidate.cutoffs;
      check(sources?.includes(step.source)&&millis(step.through)&&step.through<=at
        &&step.through>=(progress.get(step.source)??0));
      progress.set(step.source,step.through);
    }else{
      fields(step,'kind at');
      check(kind==='clock'||kind==='restart');
    }
  }
  return {clock,progress};
}

// 每行按业务标识和观察时刻对照，额外、缺失、状态或单位不符都要显式列出。
function outputIndex(rows){
  check(Array.isArray(rows));
  const index=new Map();
  for(const row of rows){
    exactFields(row,['at','key','state','value','unit'],['reason']);
    check(millis(row.at)&&text(row.key)&&text(row.state)&&typeof row.unit==='string'
      &&(row.reason===undefined||text(row.reason))
      &&(row.value===null||Number.isFinite(row.value)||text(row.value)));
    const id=JSON.stringify([row.at,row.key]);
    check(!index.has(id));
    index.set(id,row);
  }
  return index;
}

export function compareOutputs(expected,actual){
  const left=outputIndex(expected),right=outputIndex(actual);
  check(left.size>0);
  return [...new Set([...left.keys(),...right.keys()])].map(id=>{
    const want=left.get(id),got=right.get(id);
    const {at,key}=want??got;
    // 解释是实际结果附带的依据，不参与数值、单位和状态的严格比对。
    const match=Boolean(want&&got&&want.state===got.state&&want.value===got.value&&want.unit===got.unit);
    return {at,key,want,got,match};
  }).sort((a,b)=>a.at-b.at);
}

// 样本和预期由隔离服务解析。脚本不能夹带正式目标，既有 v2 命令只接收已核实的引用。
export function bindTrial(candidate,steps,resolved,requestId){
  const {sampleVersion,clockScriptId,expectationId,expected}=resolved;
  check(steps.length&&same(steps,resolved.steps)&&same(candidate.plan,resolved.plan));
  inspectScript(steps,candidate);
  check(outputIndex(expected).size>0);
  const request={action:'TRIAL',base:candidate.plan.graph,requestId:identity(requestId)};
  return copyWireValue({request,plan:candidate.plan,sampleVersion:identity(sampleVersion),
    clockScriptId:identity(clockScriptId),expectationId:identity(expectationId),outputMode:'ISOLATED'});
}

export function readReport(message,trial){
  const data=unpack(message,'report');
  fields(data,'trial reportId actualOutputId passed');
  check(same(trial,data.trial)&&trial.outputMode==='ISOLATED'&&typeof data.passed==='boolean');
  identity(data.reportId);
  identity(data.actualOutputId);
  return copyWireValue(data);
}

// 仅由已启用隔离接口的宿主注入。网络失败、未知回执或查无记录均交给原请求查证。
export function trialTransport(client){
  const root=graph=>'/api/workbench/spaces/'+encodeURIComponent(identity(graph.spaceId));
  return {
    submit(trial,signal){
      const {request,plan}=trial;
      fields(trial,'request plan sampleVersion clockScriptId expectationId outputMode');
      check(request.action==='TRIAL'&&trial.outputMode==='ISOLATED'&&same(request.base,plan.graph));
      const graph=root(request.base)+'/graphs/'+encodeURIComponent(identity(request.base.graphId));
      // 首次提交也要再审原图并回放。超过等待上限只允许查原号。
      return client.call(graph+'/isolated-trials','POST',{formatVersion:2,kind:'trial',data:trial},signal,{timeoutMillis:110_000});
    },
    lookup(request,signal){
      const path=root(request.base)+'/trial-requests/'+encodeURIComponent(identity(request.requestId));
      return client.call(path,'GET',null,signal);
    }
  };
}
