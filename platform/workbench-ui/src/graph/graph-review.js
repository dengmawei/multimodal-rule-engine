import {configForPage} from './configuration-wire.js';
import {resolvedNode,sameEnd} from './port-contract.js';
import {sourceKey,upstreamFields} from './form-model.js';
import {timeContext,timeError} from './branch-time.js';
import {exactFields,identity} from '../preview/wire-values.js';

export function checkPointOptions(value,array){
  exactFields(value,['snapshot','roles']);
  identity(value.snapshot);
  const seen=new Set();
  for(const role of array(value.roles,256)){
    exactFields(role,['id','label','unit']);
    if(seen.has(identity(role.id))||[role.label,role.unit].some(v=>typeof v!=='string'||!v.trim()||v.length>128))
      throw new Error('RESPONSE_INVALID');
    seen.add(role.id);
  }
}

// 资产输入只写快照标识和角色。测点身份、授权、单位与冻结绑定由服务复核。
export function pointConfig(node,proof,ids){
  const options=proof?.pointOptions;
  if(node.operatorType!=='asset.input'||!options||!ids.length||ids.length>32||new Set(ids).size!==ids.length)
    throw new Error('POINT_SELECTION_INVALID');
  const config=configForPage(node.configJson);
  if(config.snapshot!==undefined&&config.snapshot!==options.snapshot)throw new Error('SNAPSHOT_MISMATCH');
  const roles=ids.map(id=>{
    const role=options.roles.find(r=>r.id===id);
    if(!role)throw new Error('POINT_SELECTION_INVALID');
    return {id,unit:role.unit};
  });
  return {...config,snapshot:options.snapshot,roles};
}

export function downstream(graph,ids){
  const seen=new Set(ids);
  for(const id of seen){
    for(const edge of graph.edges)if(edge.from.nodeId===id)seen.add(edge.to.nodeId);
  }
  return seen;
}

// 变更时沿旧边和新边同时找影响范围，断线的接收端也立即失效，环路不会无限遍历。
export function changedNodes(previous,next){
  const ids=new Set();
  for(const [before,after] of [[previous,next],[next,previous]]){
    for(const node of before.nodes)if(!after.nodes.includes(node))ids.add(node.nodeId);
    for(const edge of before.edges)if(!after.edges.includes(edge))ids.add(edge.to.nodeId);
  }
  return downstream({edges:[...previous.edges,...next.edges]},ids);
}

export function portLabel(node,port,proof){
  if(port.displayName)return port.displayName;
  const role=node.operatorType==='asset.input'&&proof?.pointOptions?.roles.find(r=>r.id===port.portId);
  return role?.label||port.portId;
}

export function portUnit(port){
  const fields=port.direction==='INPUT'?port.guidance?.requirements:port.fields;
  const units=new Set(fields?.map(f=>f.unit).filter(Boolean));
  return units.size===1?[...units][0]:'';
}

// 只承接已接通的同一输入端口。多单位不猜测，跨节点只看该节点自己的输出声明。
export function inheritedUnits(graph,node,analysis){
  const byPort=new Map();
  for(const field of upstreamFields(graph,analysis,node.nodeId)){
    if(!field.unit)continue;
    if(!byPort.has(field.toPort))byPort.set(field.toPort,new Set());
    byPort.get(field.toPort).add(field.unit);
  }
  return new Map([...byPort].filter(([,units])=>units.size===1).map(([id,units])=>[id,[...units][0]]));
}

export function pageConfig(node){
  try{return configForPage(node.configJson);}catch{return null;}
}

// 原有但已失效的严格策略必须原样留给用户修复。新增或改选时，JSON、复用和随包页也需同一份能力。
export function strictChangeError(graph,next,contexts){
  for(const node of next.nodes){
    const original=graph.nodes.find(n=>n.nodeId===node.nodeId);
    if(original===node)continue;
    const value=pageConfig(node)?.branchTime;
    if(value?.policy!=='STRICT')continue;
    const samePackage=original&&original.packageDigest===node.packageDigest&&original.catalogGeneration===node.catalogGeneration;
    if(samePackage&&JSON.stringify(pageConfig(original)?.branchTime)===JSON.stringify(value))continue;
    const reason=timeError(samePackage?contexts.get(node.nodeId):null,value);
    if(reason)return reason;
  }
  return '';
}

// 保留原连线与字段引用。只补充页面能核实的阻断，不能从可见字段推断服务已批准执行。
export function reviewGraph(graph,analysis,references){
  const issues=[];
  const contexts=new Map();
  const configs=new Map(graph.nodes.map(n=>[n.nodeId,pageConfig(n)]));
  for(const node of graph.nodes){
    const nodeId=node.nodeId;
    const proof=resolvedNode(node,analysis);
    const config=configs.get(node.nodeId);
    if(node.operatorType==='asset.input'&&proof?.pointOptions&&Array.isArray(config?.roles)){
      for(const role of config.roles){
        const selected=proof.pointOptions.roles.find(r=>r.id===role?.id);
        if(config.snapshot!==proof.pointOptions.snapshot||!selected||selected.unit!==role.unit)
          issues.push({nodeId,portId:role?.id,code:'POINT_ROLE_CHANGED'});
      }
    }
    const refs=references.filter(r=>r.target===nodeId);
    if(refs.length){
      const keys=new Set(upstreamFields(graph,analysis,nodeId).map(sourceKey));
      for(const ref of refs)if(!keys.has(ref.key))issues.push({
        nodeId,portId:ref.toPort,code:'FIELD_REFERENCE_INVALID',fieldPath:ref.fieldId
      });
    }
    if(!proof)continue;
    for(const edge of graph.edges.filter(e=>e.to.nodeId===nodeId)){
      const from=graph.nodes.find(n=>n.nodeId===edge.from.nodeId);
      const source=from&&resolvedNode(from,analysis);
      const output=source?.ports.find(p=>p.direction==='OUTPUT'&&p.portId===edge.from.portId);
      const input=proof.ports.find(p=>p.direction==='INPUT'&&p.portId===edge.to.portId);
      const check=output?.guidance?.checks.find(c=>sameEnd(c,edge.to));
      if(!input||(source&&!output)||check&&check.code!=='MATCH'){
        issues.push({nodeId,edgeId:edge.edgeId,portId:edge.to.portId,
          code:check?.code==='FIELD_UNIT_MISMATCH'?'INPUT_FIELD_UNIT_MISMATCH':'PORT_CHANGED',fieldPath:check?.fieldPath});
      }
    }
  }
  const blocked=downstream(graph,issues.map(i=>i.nodeId));
  for(const node of graph.nodes){
    const time=timeContext(graph,node,analysis,blocked);
    if(time)contexts.set(node.nodeId,time);
    const config=configs.get(node.nodeId);
    if(config&&Object.hasOwn(config,'branchTime')){
      const reason=timeError(time,config.branchTime);
      if(reason)issues.push({nodeId:node.nodeId,code:'BRANCH_TIME_INVALID',fieldPath:reason});
    }
  }
  return {contexts,issues:issues.map(issue=>({...issue,severity:'ERROR'}))};
}
