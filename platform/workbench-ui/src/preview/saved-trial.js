import {canonicalWireValue,copyWireValue,exactFields,identity,revision} from './wire-values.js';
import {explainPlan,inspectScript,projectPlan,trialTransport} from './isolated-trial.js';

const same=(a,b)=>canonicalWireValue(a)===canonicalWireValue(b);
const digest=value=>typeof value==='string'&&/^sha256:[0-9a-f]{64}$/.test(value);
const time=value=>Number.isSafeInteger(value)&&value>=0;
function requireTrial(ok){
  if(!ok)throw new Error('INVALID_ISOLATED_EVIDENCE');
}

function validOutput(value,unit,at,inputs){
  if(unit==='power-integral'){
    const [member,start,end,quality,covered,missing,confirmed,full,reason,...extra]=value.split('|');
    const number=v=>/^(0|[1-9]\d*)(\.\d{1,6})?$/.test(v);
    return !extra.length&&inputs.some(p=>p.sourceId===member)
      &&[start,end,covered,missing].every(v=>/^(0|[1-9]\d*)$/.test(v)&&time(Number(v)))
      &&Number(end)===at&&at%60000===0&&at-Number(start)===60000&&Number(covered)+Number(missing)===60000
      &&number(confirmed)&&(missing==='0'?quality==='GOOD'&&full===confirmed&&reason==='NONE'
        :quality==='UNKNOWN'&&full==='UNAVAILABLE'&&['NO_BASELINE','CONFLICT','BAD_SAMPLE','EXPIRED'].includes(reason));
  }
  if(unit==='meter-report'){
    const [view,point,start,end,status,known,total,...extra]=value.split('|');
    const number=v=>/^\d+(\.\d+)?$/.test(v);
    return !extra.length&&['SHIFT','NATURAL_DAY'].includes(view)&&identity(point)
      &&/^-?\d+$/.test(start)&&/^-?\d+$/.test(end)&&Number(start)<Number(end)
      &&(status==='COMPLETE'?number(total)&&known===total:total==='UNAVAILABLE'
        &&(status==='PARTIAL'?number(known):status==='UNAVAILABLE'&&known==='UNAVAILABLE'));
  }
  if(unit==='event'||unit==='alarm-count'){
    if(['TRIGGERED','RECOVERED'].includes(value))return true;
    return unit==='alarm-count'&&value.split(',').every(item=>
      /^[a-zA-Z0-9_.:-]+=(?:\d+|UNAVAILABLE)\/(?:COMPLETE|MISSING_OBJECT|IDENTITY_CONFLICT|UNKNOWN_CONDITION)$/.test(item));
  }
  return value==='UNAVAILABLE'||/^-?\d+(\.\d+)?$/.test(value);
}

// 保留十进制原文与业务时间。序号属于预期的一部分，同刻的两次转换也要逐项核对。
function rows(values,unit,inputs){
  requireTrial(Array.isArray(values)&&values.length<=128);
  return values.map(({atMillis,value},index)=>{
    requireTrial(time(atMillis)&&typeof value==='string'&&validOutput(value,unit,atMillis,inputs));
    return {at:atMillis,key:'第 '+(index+1)+' 项',value,unit,state:'FINAL'};
  });
}

const kinds={sample:'DATA',clock:'CLOCK',progress:'PROGRESS',cutoff:'CUTOFF',restart:'RESTART'};
function checkTrace(trace,steps){
  requireTrial(Array.isArray(trace)&&trace.length===steps.length);
  return trace.map((row,index)=>{
    const step=steps[index];
    requireTrial(row.kind===kinds[step.kind]&&row.atMillis===step.at
      &&row.source===(step.point??step.source??null)&&row.sampledMillis===(step.sampled??null)
      &&row.receivedMillis===(step.kind==='sample'?step.received??step.at:null)
      &&row.throughMillis===(step.through??null)&&time(row.pending)
      &&(row.nextDue===null||time(row.nextDue))
      &&(step.kind==='sample'?['BUFFERED','LATE'].includes(row.decision):row.decision===row.kind));
    return {decision:row.decision,pending:row.pending,nextDue:row.nextDue};
  });
}

// detail 包含原始事件，可能大于普通小消息上限。仅提取本页所需投影，不把事件原文送入编辑器。
export function readTrialDetail(data,report,material){
  exactFields(data,['report','output','scriptDigest','stale']);
  requireTrial(same(data.report,report)&&typeof data.stale==='boolean'&&digest(report.actualOutputId));
  if(data.stale)return {stale:true};
  const {status,namespace,expected,actual,trace,diagnostics}=data.output;
  requireTrial(digest(data.scriptDigest)&&data.scriptDigest===material.scriptDigest
    &&same(expected,material.expected)&&['COMPLETED','FAILED','WAITING'].includes(status)
    &&report.passed===(status==='COMPLETED')&&(!report.passed||same(expected,actual))
    &&Array.isArray(diagnostics)&&diagnostics.every(code=>typeof code==='string'));
  return {
    reportId:report.reportId,actualOutputId:report.actualOutputId,rows:rows(actual,material.unit,material.inputs),
    detail:{status,namespace:identity(namespace),diagnostics,trace:checkTrace(trace,material.steps)}
  };
}

// 草稿的保存资格不能替代隔离授权。每次查询均由服务端按当前主体和原修订独立编译。
export async function savedTrialPlan(client,base,signal){
  const graph={spaceId:identity(base.space),graphId:identity(base.graphId),graphRevision:base.revision};
  revision(graph.graphRevision);
  const root='/api/workbench/spaces/'+encodeURIComponent(graph.spaceId);
  const path=root+'/graphs/'+encodeURIComponent(graph.graphId)+'/revisions/'+graph.graphRevision;
  // 场景再审与预检共用 75 秒整图规划上限。
  const message=await client.call(path+'/isolated-trial-plan','GET',null,signal,{timeoutMillis:85_000});
  requireTrial(!signal.aborted);
  return explainPlan(message,{graph,previewId:'trial',editSequence:0});
}

// 每个已授权脚本使用一份与离线原件同源的只读投影。工作台接口不接受自由上传的事件或目标。
export async function openSavedTrial({client,context,material,signal}){
  requireTrial(context.authorized===true&&context.saved===true&&!signal.aborted);
  const base=copyWireValue(context.base);
  const approved=copyWireValue(material);
  const plan=await savedTrialPlan(client,base,signal);
  const root='/api/workbench/spaces/'+encodeURIComponent(base.space);

  // 独立准入由已保存图编译，序号固定为零。编辑器代次另行比较，不能替换计划指纹或解除正式阻断。
  requireTrial(!signal.aborted&&time(base.localRevision)&&same(approved.plan,plan.plan)
    &&digest(approved.scriptDigest)&&['STRICT','TIMELY'].includes(approved.policy)
    &&typeof approved.unit==='string'&&approved.unit.length>0);
  const sources=approved.inputs.map(input=>({sourceId:input.sourceId??input.businessPointId,trusted:approved.policy==='STRICT'}));
  const candidate=projectPlan(plan,approved,sources);
  candidate.cutoffs=approved.unit==='meter-report'
    ?sources.flatMap(({sourceId})=>['shift:'+sourceId,'day:'+sourceId])
    :sources.filter(source=>!source.trusted).map(source=>source.sourceId);
  inspectScript(approved.steps,candidate);
  const expected=rows(approved.expected,approved.unit,approved.inputs);
  const {sampleVersion,clockScriptId,expectationId,steps}=approved;

  return {
    ...trialTransport(client),
    candidate(current){
      requireTrial(!signal.aborted&&current.authorized===true&&current.saved===true&&same(current.base,base));
      return copyWireValue(candidate);
    },
    resolve(ref,input){
      requireTrial(!signal.aborted&&same(ref,plan.plan)&&same(input,steps));
      return {plan:plan.plan,steps,sampleVersion,clockScriptId,expectationId,expected};
    },
    async outputs(report,readSignal){
      const id=encodeURIComponent(identity(report.trial.request.requestId));
      const detail=await client.call(root+'/trial-requests/'+id+'/output','GET',null,readSignal);
      return readTrialDetail(detail,report,approved);
    }
  };
}
