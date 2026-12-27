import {exactFields,identity,revision} from '../preview/wire-values.js';

function requireValid(condition){
  if(!condition)throw new Error('INVALID_EVIDENCE');
}
const millis=value=>Number.isSafeInteger(value)&&value>=0;
const positive=value=>millis(value)&&value>0;
const fields=(object,keys)=>exactFields(object,keys.split(' '));
const matches=(actual,expected)=>Object.entries(expected).every(([key,value])=>actual[key]===value);
const hasText=value=>typeof value==='string'&&value.trim().length>0;
const graphKeys='spaceId graphId graphRevision';

export function checkContext(context){
  fields(context,'graph runId objectId sourceId nodeId eventId startMillis endMillis observedAtMillis');
  fields(context.graph,graphKeys);
  identity(context.graph.spaceId);
  identity(context.graph.graphId);
  revision(context.graph.graphRevision);
  for(const key of ['runId','objectId','sourceId','nodeId','eventId'])identity(context[key]);
  requireValid(millis(context.startMillis)&&millis(context.endMillis)&&context.endMillis>context.startMillis
    &&millis(context.observedAtMillis));
}

export function unpack(message,kind){
  fields(message,'formatVersion kind data');
  if(message.kind==='error'&&message.data?.code==='ACCESS_DENIED')
    throw Object.assign(new Error('ACCESS_DENIED'),{status:403});
  requireValid(message.formatVersion===2&&message.kind===kind);
  return message.data;
}

export function readImpact(message,space){
  const data=unpack(message,'home');
  fields(data,'context action impact');
  checkContext(data.context);
  requireValid(data.action==='OPEN_NODE'&&hasText(data.impact)&&data.context.graph.spaceId===space);
  return data;
}

export function readWindow(message,context){
  const data=unpack(message,'draft');
  fields(data,'graph editSequence title objectId asset calendar inputs output downstream method windowMillis validityMillis minimumCoveragePercent minimumMembers editorStateJson');
  fields(data.graph,graphKeys);
  // 继承日历也必须绑定原空间的精确修订。资产版本不套用日历的十进制约束。
  if(data.calendar!==null){
    fields(data.calendar,'spaceId resourceId publishedVersion origin');
    requireValid(data.calendar.spaceId===context.graph.spaceId);
    identity(data.calendar.resourceId);
    revision(data.calendar.publishedVersion);
  }
  requireValid(matches(data.graph,context.graph)&&data.objectId===context.objectId&&hasText(data.title)
    &&millis(data.editSequence)&&Array.isArray(data.inputs)&&data.inputs.length>0&&Array.isArray(data.downstream)
    &&data.output.nodeId===context.nodeId&&data.method==='TIME_WEIGHTED_THEN_EQUAL'
    &&data.windowMillis===context.endMillis-context.startMillis&&positive(data.validityMillis)
    &&positive(data.minimumMembers)&&Number.isFinite(data.minimumCoveragePercent)
    &&data.minimumCoveragePercent>=0&&data.minimumCoveragePercent<=100);
  for(const input of data.inputs){
    fields(input,'deviceId businessPointId fieldPath type unit from to');
    requireValid(input.to.nodeId===context.nodeId&&hasText(input.unit));
    identity(input.businessPointId);
    identity(input.deviceId);
  }
  for(const port of [data.output,...data.inputs.flatMap(i=>[i.from,i.to]),...data.downstream]){
    fields(port,'nodeId portId');
    identity(port.nodeId);
    identity(port.portId);
  }
  return data;
}

function checkAttempt(original){
  fields(original,'spaceId runId targetId bindingRevision effectId attemptId');
  revision(original.bindingRevision);
  for(const id of Object.values(original))identity(id);
}

export function checkTarget(row){
  fields(row,'original receipt confirmedAtMillis sendCount allowedAction');
  checkAttempt(row.original);
  requireValid(positive(row.sendCount));
  if(row.receipt==='CONFIRMED')
    requireValid(millis(row.confirmedAtMillis)&&row.allowedAction==='NONE');
  else requireValid(row.receipt==='UNKNOWN'&&row.confirmedAtMillis===null
    &&['NONE','LOOKUP_ATTEMPT'].includes(row.allowedAction));
}

// 观察历史可早于固定事件；它不能替代原时刻的诊断，更不能据此取得查证资格。
export function readObservation(message,pin,history=false){
  const data=unpack(message,'observation');
  fields(data,'context branch cutoffMillis trustedThroughMillis finalizedAtMillis result members expectedMembers samples computation targets');
  const {context,result,branch,cutoffMillis,trustedThroughMillis,finalizedAtMillis,targets}=data;
  checkContext(context);
  const {graph,observedAtMillis,eventId,...scope}=pin;
  requireValid(matches(context.graph,graph)&&matches(context,scope));
  if(history)requireValid(context.observedAtMillis<=observedAtMillis);
  else requireValid(context.eventId===eventId&&context.observedAtMillis===observedAtMillis);

  fields(result,'state completeness value unit reason resultKey resultRevision');
  requireValid(hasText(result.unit)&&hasText(result.reason)&&positive(data.expectedMembers)
    &&Array.isArray(data.samples)&&Array.isArray(data.members)
    &&data.members.length<=data.expectedMembers&&Array.isArray(targets));
  const timely=branch==='TIMELY';
  requireValid(timely?millis(cutoffMillis)&&trustedThroughMillis===null:
    branch==='COMPLETE'&&cutoffMillis===null&&(trustedThroughMillis===null||millis(trustedThroughMillis)));
  if(result.state==='FINAL'){
    identity(result.resultKey);
    revision(result.resultRevision);
    requireValid(Number.isFinite(result.value)&&millis(finalizedAtMillis)&&finalizedAtMillis<=context.observedAtMillis
      &&(result.completeness==='PARTIAL'||result.completeness===(timely?'AS_RECEIVED':'VERIFIED'))
      &&(timely?cutoffMillis===finalizedAtMillis:trustedThroughMillis>=context.endMillis));
  }else{
    requireValid(['WAITING','MISSING','EXPIRED'].includes(result.state)
      &&result.completeness===(result.state==='WAITING'?'PENDING':'UNAVAILABLE')
      &&result.value===null&&result.resultKey===null&&result.resultRevision===null
      &&finalizedAtMillis===null&&['NOT_OBSERVED','NOT_COMMITTED'].includes(data.computation));
  }
  const events=new Map();
  for(const sample of data.samples){
    fields(sample,'eventId deviceId sampledAtMillis receivedAtMillis takenOverAtMillis validUntilMillis value included reason');
    identity(sample.deviceId);
    identity(sample.eventId);
    requireValid([sample.sampledAtMillis,sample.receivedAtMillis,sample.takenOverAtMillis,sample.validUntilMillis].every(millis)
      &&Number.isFinite(sample.value)&&typeof sample.included==='boolean'&&hasText(sample.reason)
      &&!events.has(sample.eventId)&&sample.takenOverAtMillis<=context.observedAtMillis
      &&!(timely&&sample.included&&sample.takenOverAtMillis>cutoffMillis));
    events.set(sample.eventId,sample);
  }
  for(const member of data.members){
    fields(member,'deviceId objectId currentEventId coveredMillis mean segments');
    identity(member.deviceId);
    requireValid(millis(member.coveredMillis)&&Number.isFinite(member.mean)&&Array.isArray(member.segments));
    for(const segment of member.segments){
      fields(segment,'eventId startMillis endMillis');
      const sample=events.get(segment.eventId);
      requireValid(millis(segment.startMillis)&&millis(segment.endMillis)&&segment.startMillis<segment.endMillis
        &&segment.startMillis>=context.startMillis&&segment.endMillis<=context.endMillis
        &&sample?.included&&sample.deviceId===member.deviceId);
    }
  }
  requireValid(['COMMITTED','NOT_OBSERVED','NOT_COMMITTED'].includes(data.computation)
    &&(!targets.length||data.computation==='COMMITTED'));
  for(const row of targets){
    checkTarget(row);
    requireValid(row.original.spaceId===graph.spaceId&&row.original.runId===context.runId
      &&(row.confirmedAtMillis===null||row.confirmedAtMillis<=context.observedAtMillis));
  }
  return data;
}

// 查证只读既有尝试。不能用同目标的其他绑定、效果或新尝试回答原请求。
export async function lookupAttempt(client,context,row,signal){
  checkTarget(row);
  const {spaceId,runId,targetId,bindingRevision,effectId,attemptId}=row.original;
  requireValid(context.graph.spaceId===spaceId&&context.runId===runId&&row.allowedAction==='LOOKUP_ATTEMPT');
  const path=`/api/control/spaces/${spaceId}/runs/${runId}/targets/${targetId}`
    +`/bindings/${bindingRevision}/effects/${effectId}/attempts/${attemptId}`;
  const answer=unpack(await client.call(path,'GET',null,signal),'attemptReceipt');
  checkTarget(answer);
  requireValid(matches(answer.original,row.original)&&answer.sendCount===row.sendCount);
  return answer;
}

export const seconds=ms=>ms==null?'未提供':ms/1000+' 秒';
export const period=c=>'['+c.startMillis/1000+', '+c.endMillis/1000+') 秒';
export const frameKey=frame=>[frame.branch,frame.context.eventId,frame.context.observedAtMillis].join('/');
export function resultText(result){
  if(result.value!=null)return result.value+' '+result.unit;
  return {WAITING:'等待可信进度',MISSING:'缺少读数',EXPIRED:'读数已失效'}[result.state]??'结果未知';
}
export function deliveryText(targets){
  if(!targets.length)return '尚无目标回执';
  const confirmed=targets.filter(t=>t.receipt==='CONFIRMED').length;
  return '已确认 '+confirmed+' / '+targets.length+(confirmed<targets.length?'，仍有回执待核实':'');
}
