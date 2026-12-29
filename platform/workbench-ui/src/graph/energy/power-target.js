import {canonicalWireValue,exactFields,identity,revision} from '../../preview/wire-values.js';
import {eventTargets,sameEventBindings} from '../outputs/event-target.js';

const same=(a,b)=>canonicalWireValue(a)===canonicalWireValue(b);
const edge={edgeId:'integral.in',from:{nodeId:'source',portId:'out'},to:{nodeId:'integral',portId:'in'}};
const audit={nodeId:'integral',portId:'out',mode:'DISCARD_AUDITED'};
const fields={
  field:{type:'STRING'},direction:{type:'STRING'},start:{type:'TIMESTAMP'},end:{type:'TIMESTAMP'},
  sampleId:{type:'STRING'},sampleTime:{type:'TIMESTAMP'},validUntil:{type:'TIMESTAMP'},
  coveredMillis:{type:'INT64'},missingMillis:{type:'INT64'},quality:{type:'STRING'},reason:{type:'STRING'},
  area:{type:'DECIMAL:38:6',unit:'kW*ms'},confirmed:{type:'DECIMAL:30:6',unit:'kWh'},full:{type:'DECIMAL:30:6',unit:'kWh'}
};

// 目录只用于选择。若本次预检已有成员，先排除范围不一致的目标；服务端还会按原顺序核对资源摘要。
export function powerTargets(rows,space,group,members){
  return eventTargets(rows,space,group,members,fields);
}

// 带来源的功率图只有一条边和一个终点。只接受工作台回传的摘要，不从目录推算或补成审计。
export function powerAttachment(graph,scope){
  if(scope?.selection?.kind!=='POWER')return false;
  try{
    const {roles,scopeId,scopeVersion,snapshotDigest}=scope.selection;
    exactFields(roles,['power']);
    identity(roles.power);
    if(scopeId!==null||scopeVersion!==null||scope.calendar!==null||
        snapshotDigest!==null&&!/^sha256:[a-f0-9]{64}$/.test(snapshotDigest))return false;
    const source=graph.nodes.find(n=>n.nodeId==='source');
    if(graph.nodes.length!==2||
        source?.operatorType!=='gewu.industrial.power-reading'||!same(JSON.parse(source.configJson),{})||
        !graph.nodes.some(n=>n.nodeId==='integral'&&n.operatorType==='gewu.industrial.power-integral')||
        !same(graph.edges,[edge])||graph.terminals?.length!==1)return false;
    const t=graph.terminals[0];
    if(!scope.targets.length)return same(t,audit);
    exactFields(t,['nodeId','portId','mode','targetId','bindingRevision','resourceDigest']);
    identity(t.targetId);revision(t.bindingRevision);
    return t.nodeId==='integral'&&t.portId==='out'&&t.mode==='HTTP_RECEIPT'&&
      typeof t.resourceDigest==='string'&&/^sha256:[a-f0-9]{64}$/.test(t.resourceDigest)&&
      same(scope.targets,[{id:t.targetId,bindingRevision:t.bindingRevision}]);
  }catch{return false;}
}

// 重选时用服务端新建的成对终点与场景。图和绑定未变才可保留本地节点原文和布局。
export function rebindPower(draft,generated){
  const current=draft.editor.scenarioPlan,next=generated.editor.scenarioPlan;
  if(!powerAttachment(draft.graph,current)||!powerAttachment(generated.graph,next)||
      !sameEventBindings(draft,generated))
    throw new Error('POWER_BINDING_CHANGED');
  return {graph:{...draft.graph,terminals:generated.graph.terminals},editor:{...draft.editor,...generated.editor}};
}
