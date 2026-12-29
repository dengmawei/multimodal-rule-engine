import {canonicalWireValue,exactFields,identity,revision} from '../../preview/wire-values.js';
import {eventTargets,sameEventBindings} from '../outputs/event-target.js';

const same=(a,b)=>canonicalWireValue(a)===canonicalWireValue(b);
const fields=Object.fromEntries([
  ...['runScope','definitionId','definitionVersion','ruleVersion','episodeId','eventId','transition',
    'condition','evidenceId','policy'].map(name=>[name,{type:'STRING'}]),
  ...['conditionSince','triggeredAt','effectiveTime','evidenceTime'].map(name=>[name,{type:'TIMESTAMP'}])
]);
const types={source:'gewu.industrial.group-temperature-snapshot',condition:'condition.evaluate',
  'sustained-alarm':'alarm.sustained',mapping:'statistics.alarm-event-mapping',count:'statistics.event-count'};
const chain=Object.keys(types);
const audit=[{nodeId:'count',portId:'out',mode:'DISCARD_AUDITED'}];

export function alarmTargets(rows,space,group,members){
  return eventTargets(rows,space,group,members,fields);
}

export function managedAlarm(graph,scope){
  return scope?.selection?.kind==='ALARM'&&graph.nodes.some(n=>n.nodeId==='source');
}

// 旁路只对应持续告警原事件，保留全部四条业务边和末端审计。资源摘要只能由工作台提供。
export function alarmAttachment(graph,scope){
  try{
    if(!managedAlarm(graph,scope)||!same(graph.terminals,audit)||graph.nodes.length!==5||graph.edges.length!==4||
        !chain.every(id=>graph.nodes.some(n=>n.nodeId===id&&n.operatorType===types[id]))||
        !chain.slice(1).every((id,i)=>graph.edges.some(e=>same(e,{edgeId:id+'.in',
          from:{nodeId:chain[i],portId:'out'},to:{nodeId:id,portId:'in'}}))))return false;
    // 旧图可能保留旧输出面板的意图，但没有原图旁路时不从这些引用推导交付责任。
    if(!Object.hasOwn(graph,'alarmDelivery'))return true;
    const delivery=graph.alarmDelivery;
    exactFields(delivery,['targetId','bindingRevision','resourceDigest']);
    identity(delivery.targetId);revision(delivery.bindingRevision);
    return typeof delivery.resourceDigest==='string'&&/^sha256:[0-9a-f]{64}$/.test(delivery.resourceDigest)&&
      same(scope.targets,[{id:delivery.targetId,bindingRevision:delivery.bindingRevision}]);
  }catch{return false;}
}

// 同一组、同一来源和原包才允许重选。只替换工作台回传的旁路和成对目标，保留本地参数和布局。
export function rebindAlarm(draft,generated){
  if(!alarmAttachment(draft.graph,draft.editor.scenarioPlan)||
      !alarmAttachment(generated.graph,generated.editor.scenarioPlan)||!sameEventBindings(draft,generated))
    throw new Error('ALARM_BINDING_CHANGED');
  const {alarmDelivery,...graph}=draft.graph;
  const {publicationPanel,...editor}=draft.editor;
  if(generated.graph.alarmDelivery)graph.alarmDelivery=generated.graph.alarmDelivery;
  return {graph,editor:{...editor,...generated.editor}};
}
