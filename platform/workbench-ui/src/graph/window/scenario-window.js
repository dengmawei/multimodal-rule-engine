import {configForPage} from '../configuration-wire.js';
import {canonicalWireValue} from '../../preview/wire-values.js';
import {positive,sampled,weighted} from './window-config.js';

const shared=['window','field','policy','observedFromMillis','refreshMillis','coveragePercent','minimumSamples'];
const time=value=>typeof value==='string'&&/^-?(0|[1-9]\d*)$/.test(value)&&Number.isSafeInteger(Number(value));

// 同一份定义由统计节点持有，关联端逐字段继承。显式默认值与缺省字段也要和服务的比对一致。
export function resolveWindow({scope,graph,analysis,scenario}){
  const source=graph.nodes.find(n=>n.nodeId==='window');
  const equal=graph.nodes.find(n=>n.nodeId==='equal');
  const fail=(error,field='',nodeId='equal')=>({error,field,nodeId});
  if(source?.operatorType!=='gewu.industrial.window-statistics'||equal?.operatorType!=='gewu.industrial.same-window')
    return fail('缺少配套的窗口统计或同窗关联节点。');
  const edges=graph.edges.filter(e=>e.to.nodeId==='equal');
  if(edges.length!==1||edges[0].from.nodeId!=='window'||edges[0].from.portId!=='out'||edges[0].to.portId!=='in')
    return fail('同窗关联必须连接窗口统计输出。','/ports/in');

  const a=configForPage(source.configJson),b=configForPage(equal.configJson);
  for(const key of shared){
    if(canonicalWireValue([Object.hasOwn(a,key),a[key]??null])!==canonicalWireValue([Object.hasOwn(b,key),b[key]??null]))
      return fail('窗口定义不同，不能同窗关联。','/'+key);
  }
  const w=a.window;
  if(!time(w?.startMillis)||!time(w.endMillis)||!Number.isSafeInteger(a.observedFromMillis)
      ||w.alignment!=='FIXED'||w.timeSource!=='SAMPLE'||!['HELD','SAMPLES'].includes(w.metric)
      ||!['TIMELY','STRICT'].includes(a.policy)||b.relation!=='unit-members')
    return fail('请核对采样时间、固定窗口、统计方法与机组关系。','/window','window');

  const anchorMillis=Number(w.startMillis);
  const form={method:w.metric==='HELD'?weighted:sampled,windowMillis:Number(w.endMillis)-anchorMillis,
    minimumCoveragePercent:a.coveragePercent??100,minimumSamples:a.minimumSamples??1,
    refreshMillis:a.refreshMillis??0,minimumMembers:b.minimumMembers??0,
    memberPercent:b.memberPercent??(b.minimumMembers?0:100)};
  const summary={form,policy:a.policy,window:w,anchorMillis,observed:a.observedFromMillis,field:a.field};
  if(!scenario||!analysis)return {summary};
  const fault=analysis.diagnostics.find(issue=>issue.severity==='ERROR');
  if(fault)return fail(fault.code,fault.fieldPath,fault.nodeId);
  const clock=a.policy==='STRICT'?'EVENT_TIME':'RUNTIME_CLOCK';
  if(scenario.kind!=='WINDOW'||scenario.status!=='PRECHECKED'||analysis.status!=='PARTIAL'||analysis.plan
      ||scenario.editSequence!==scope.editSequence||scenario.groupId!==scope.selection.groupId
      ||scenario.bindingDigest!==scope.bindingDigest||scenario.groupRevision!==scope.groupRevision
      ||![source,equal].every(n=>scenario.clocks[n.nodeId]===clock&&analysis.nodes.some(row=>
        row.nodeId===n.nodeId&&row.packageDigest===n.packageDigest&&row.catalogGeneration===n.catalogGeneration)))
    return {summary};
  const members=new Set(scenario.members);
  if(!members.size||members.size!==scenario.members.length||members.size>16||scenario.points.length!==members.size
      ||!scenario.points.every(p=>p.role===a.field&&p.unit===w.unit&&members.delete(p.member)))
    return fail('成员、点位或单位与本次预检不一致。','/window','window');

  return {summary,binding:{groupId:scenario.groupId,snapshotId:scenario.groupRevision,
    fieldPath:a.field,unit:w.unit,anchorMillis,inputs:scenario.points}};
}

export function firstWindow(model,width){
  return model.anchorMillis+Math.ceil((model.observed-model.anchorMillis)/width)*width;
}

// 仅组端有成员门槛。切换统计法时按原包约束复位非活动门槛，避免携带失效参数。
export function windowChanges(model,form){
  const common={window:{...model.window,endMillis:String(model.anchorMillis+form.windowMillis),
    metric:form.method===weighted?'HELD':'SAMPLES'},refreshMillis:form.refreshMillis,
    minimumSamples:form.method===sampled?form.minimumSamples:1,
    coveragePercent:form.method===weighted?form.minimumCoveragePercent:100};
  return {window:common,equal:{...common,minimumMembers:form.minimumMembers,memberPercent:form.memberPercent}};
}

export function checkThreshold(form){
  return Number.isInteger(form.memberPercent)&&form.memberPercent>=0&&form.memberPercent<=100
    &&(positive(form.minimumMembers)?form.memberPercent===0:form.minimumMembers===0&&form.memberPercent>0);
}
