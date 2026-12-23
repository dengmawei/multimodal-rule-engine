import {connectionError} from './temperature.js';

const kinds={INPUT:'采样输入',ROW:'单行',COLLECTION:'按组集合'};
const errors={
  EVENT_INCOMPATIBLE:'事件结构、时间或变更语义不兼容',
  FIELD_MISSING:'缺少必需字段',
  FIELD_NULLABLE:'字段可能为空',
  FIELD_TYPE_MISMATCH:'字段类型不匹配',
  FIELD_UNIT_MISMATCH:'字段单位不匹配'
};
export const kindLabel=port=>port.guidance?.kinds.map(kind=>kinds[kind]??kind).join(' / ');
export const sameEnd=(a,b)=>a?.nodeId===b.nodeId&&a?.portId===b.portId;

export function resolvedNode(node,analysis){
  return analysis?.nodes?.find(row=>row.nodeId===node.nodeId&&row.packageDigest===node.packageDigest
    &&row.catalogGeneration===node.catalogGeneration);
}

// 推荐、点击、拖动及手动 ID 共用判定。无解析结果时只允许暂连，不能声称兼容。
export function portDecision(graph,analysis,from,to){
  if(from.nodeId===to.nodeId)return {error:'请选择另一个节点的输入端口。'};
  if(graph.edges.length>=128)return {error:'已达到连线数量上限。'};
  if(graph.edges.some(edge=>sameEnd(edge.from,from)&&sameEnd(edge.to,to)))return {error:'这两个端口已经连接。'};

  const ports=[];
  for(const [end,side,direction] of /** @type {const} */([[from,'from','OUTPUT'],[to,'to','INPUT']])){
    const node=graph.nodes.find(n=>n.nodeId===end.nodeId);
    if(!node)return {error:'原节点已移除，请重新选择。'};
    if(side==='to'&&node.operatorType==='gewu.result.publish'){
      if(end.portId!=='result')return {error:'请选择结果节点的 result 输入口。'};
      if(graph.edges.some(edge=>edge.to.nodeId===end.nodeId))return {error:'每个结果节点只能连接一条结果流。'};
    }
    const row=resolvedNode(node,analysis);
    const port=row?.ports.find(p=>p.portId===end.portId&&p.direction===direction);
    if(row&&!port)return {error:'端口不存在或方向不符，请重新选择。'};
    if(port?.guidance&&graph.edges.filter(edge=>sameEnd(edge[side],end)).length>=port.guidance.max)
      return {error:end.portId+' 已达到连接上限，请先断开已有连线。'};
    ports.push(port);
  }
  const [source,target]=ports;
  const check=target?.guidance&&source?.guidance?.checks.find(item=>sameEnd(item,to));
  if(check?.code==='MATCH')return {match:true};
  if(check)return {error:[errors[check.code]||check.code,check.fieldPath,
    kindLabel(source)+' → '+kindLabel(target)].filter(Boolean).join(' · ')};
  if(!source?.guidance&&!target?.guidance)return {error:connectionError(graph,from,to)};
  return {};
}

// 历史草稿没有提示。可选扩展一旦提供就整体校验，防止串用损坏的候选结果。
export function checkGuidance(value,identity,array){
  const require=condition=>{if(!condition)throw new Error('RESPONSE_INVALID');};
  require(Number.isInteger(value.min)&&Number.isInteger(value.max)&&value.min>=0&&value.max>=value.min);
  require(array(value.kinds,10000).length&&value.kinds.every(k=>typeof k==='string'&&k.length));
  if(value.inheritedInputPort!=null)identity(value.inheritedInputPort);
  for(const field of array(value.requirements,10000)){
    require(typeof field.path==='string'&&typeof field.type==='string'&&typeof field.nullable==='boolean'
      &&(field.unit==null||typeof field.unit==='string'));
  }
  const seen=new Set();
  for(const check of array(value.checks,1024)){
    const key=JSON.stringify([identity(check.nodeId),identity(check.portId)]);
    require(!seen.has(key)&&(check.code==='MATCH'||Object.hasOwn(errors,check.code))
      &&(check.fieldPath==null||typeof check.fieldPath==='string'));
    seen.add(key);
  }
}
