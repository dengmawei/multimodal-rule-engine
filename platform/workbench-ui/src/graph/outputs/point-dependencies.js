import {identity,revision,exactFields} from '../../preview/wire-values.js';
import {pointScope} from './point-scope.js';
import {types} from '../../assets/model.js';
import {configForPage} from '../configuration-wire.js';

export const impacts = {VALUE:'数值',TRIGGER:'触发',MEMBER:'成员',REQUIRED:'必需输入',STATE:'状态',VALIDITY:'时效'};
export const phases = {CANDIDATE:'候选',RESERVED:'已预留',BOUND:'已绑定'};
export const reasons = {
  STALE_DIRECTORY:'资产目录已变化，请刷新目标后重新确认。',
  POINT_PRODUCER_CONFLICT:'同一测点已有写入来源或预留，不能重复写入。',
  DIRECT_SOURCE:'已有设备直报，请排除对应对象。',
  CREATE_CONFLICT:'测点身份、点码或扩展权限已变化。',
  POINT_MISMATCH:'业务点、类型或单位不匹配。',
  ASSET_NOT_FOUND:'实际资产不可用。',
  UNBOUND_INPUT:'输入点尚未绑定，请先核对上游发布版本。',
  DEPENDENCY_CYCLE:'存在实际测点回路，请检查触发来源。'
};

export function check(value){
  if(!value)throw new Error('RESPONSE_INVALID');
}
function key(value){
  exactFields(value,['assetId','businessPointId']);
  identity(value.assetId);
  identity(value.businessPointId);
}
function edge(value){
  exactFields(value,['from','to','kind','role','graphId','graphRevision','nodeId','field','bindingRevision','phase']);
  key(value.from);
  key(value.to);
  for(const field of ['graphId','nodeId','field','role'])identity(value[field]);
  revision(value.graphRevision);
  revision(value.bindingRevision);
  check(Object.hasOwn(impacts,value.kind)&&Object.hasOwn(phases,value.phase));
}
export function checkEdges(rows){
  check(Array.isArray(rows)&&rows.length<=10000);
  rows.forEach(edge);
}

export function checkReport(result,plan){
  exactFields(result,['directoryRevision','issues','cycle','edges']);
  revision(result.directoryRevision);
  checkEdges(result.edges);
  checkEdges(result.cycle);
  check(Array.isArray(result.issues)&&result.issues.every(code=>Object.hasOwn(reasons,code)));
  check(result.issues.includes('DEPENDENCY_CYCLE')===!!result.cycle.length);
  // 回路中的候选定位必须来自本次实际写入清单。不能用另一修订的同名节点打开当前画布。
  const candidateKey=e=>JSON.stringify([e.graphId,e.graphRevision,e.nodeId,e.field,e.bindingRevision,
    e.from.assetId,e.from.businessPointId,e.to.assetId,e.to.businessPointId,e.kind,e.role]);
  const actual=result.edges.filter(e=>e.phase==='CANDIDATE');
  const expected=new Set(plan.writes.flatMap(w=>w.inputs.map(i=>candidateKey({
    graphId:plan.graphId,graphRevision:plan.graphRevision,nodeId:w.nodeId,field:w.field,
    bindingRevision:w.bindingRevision,from:i.point,to:w.point,kind:i.kind,role:i.role
  }))));
  for(const [i,edge] of result.cycle.entries()){
    const next=result.cycle[(i+1)%result.cycle.length];
    if(edge.phase==='CANDIDATE')check(expected.has(candidateKey(edge)));
    check(edge.to.assetId===next.from.assetId && edge.to.businessPointId===next.from.businessPointId);
  }
  check(result.directoryRevision===plan.directoryRevision||result.issues.includes('STALE_DIRECTORY'));
  for(const e of actual)check(expected.delete(candidateKey(e)));
  check(!expected.size);
  return result;
}

// 目录只提供候选映射。资产侧重新核对实际点与扩展权限，缺项、异版均不能推断可写。
export function attachScope(target,directory){
  if(!target.pointScope)return target;
  exactFields(target.pointScope,['pointCode','members']);
  const {pointCode,members}=target.pointScope;
  identity(pointCode);
  check(target.kind==='POINT'&&directory.spaceId===target.spaceId&&Array.isArray(members)&&
    members.length>0&&members.length<=1000);
  revision(directory.directoryRevision);
  const assets=new Map(directory.assets.map(a=>[a.assetId,a]));
  const [spec]=Object.values(target.fields);
  check(Object.keys(target.fields).length===1 && types.includes(spec.type) && typeof spec.unit==='string'&&spec.unit.trim());
  const ids=new Set();
  const candidates=members.map(row=>{
    exactFields(row,['assetId','businessPointId','inputs']);
    key({assetId:row.assetId,businessPointId:row.businessPointId});
    check(!ids.has(row.businessPointId));
    ids.add(row.businessPointId);
    check(Array.isArray(row.inputs)&&row.inputs.length&&row.inputs.length<=10000);
    for(const input of row.inputs){
      exactFields(input,['point','kind','role']);
      key(input.point);
      identity(input.role);
      check(Object.hasOwn(impacts,input.kind));
    }
    const asset=assets.get(row.assetId);
    const version=directory.versions?.find(v=>v.templateId===asset?.templateId&&
      v.revision===directory.inheritedRevisions?.[row.assetId]);
    const point=asset?.points.find(p=>p.pointCode===pointCode||p.businessPointId===row.businessPointId);
    const compatible=!!asset&&(!point||point.businessPointId===row.businessPointId&&point.pointCode===pointCode&&
      point.type===spec.type&&point.unit===spec.unit);
    return {...row,compatible,assetRevision:asset?.revision,canCreate:directory.writable&&version?.allowExtensions===true,
      status:!asset?'UNKNOWN':!point?'MISSING':point.binding?'DIRECT':'UNBOUND'};
  });
  return {...target,scopeRevision:directory.directoryRevision,candidates};
}

export function preflightPlan(draft,targets){
  const writes=[];
  const revisions=new Set();
  for(const node of draft.graph.nodes.filter(n=>n.operatorType==='gewu.result.publish')){
    const config=configForPage(node.configJson);
    const target=targets.find(t=>t.id===config.target);
    check(target&&target.kind===config.kind&&target.bindingRevision===config.bindingRevision);
    if(target.kind==='HTTP')continue;
    check(target.candidates&&config.fields.length===1&&config.publish==='EVERY_RESULT');
    check(Object.hasOwn(draft.editor.pointIntents??{},node.nodeId));
    const intent=draft.editor.pointIntents[node.nodeId];
    check(intent);
    const scope=pointScope(target,intent);
    check(!scope.issues.length);
    revisions.add(target.scopeRevision);
    const [field]=config.fields;
    const spec=target.fields[field.name];
    check(spec&&field.source&&spec.type===field.spec.type&&spec.unit===field.spec.unit);
    for(const {assetId,businessPointId,inputs} of target.candidates){
      if(scope.excluded.includes(assetId))continue;
      writes.push({point:{assetId,businessPointId},pointCode:target.pointScope.pointCode,
        type:spec.type,unit:spec.unit,create:scope.create.includes(assetId),nodeId:node.nodeId,
        field:field.name,bindingRevision:target.bindingRevision,inputs});
    }
  }
  check(revisions.size===1&&writes.length>0);
  return {graphId:draft.graphId,graphRevision:draft.revision,directoryRevision:[...revisions][0],writes};
}
