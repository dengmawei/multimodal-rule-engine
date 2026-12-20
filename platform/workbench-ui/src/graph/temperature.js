import guides from '../catalog/group-temperature-guide.json' with {type:'json'};
import {restriction} from '../catalog/package-reference.js';
import {bindingMatches} from '../assets/model.js';
import {check,pointFields,streamRef} from '../acquisition/stream.js';
import {canonicalWireValue} from '../preview/wire-values.js';

// 只用已核对原包的配置示例初始化空白草稿。快照与目标仍须由服务端核权、解析和编译。
export const stages=[
  {type:'gewu.point.input',label:'数据输入',output:'reading'},
  {type:'gewu.member.association',label:'成员关联',input:'sample',output:'members'},
  {type:'gewu.set.mean',label:'集合均值',input:'collection',output:'average'},
  {type:'gewu.result.output',label:'结果输出',input:'result'}
];

export function sampleOptions(catalog){
  return stages.map(stage=>({...stage,items:catalog.filter(item=>{
    const guide=guides[item.packageDigest];
    return guide&&stage.type===guide.operatorType&&!restriction(item)
      &&['packageId','packageVersion','operatorType'].every(key=>item[key]===guide[key]);
  })}));
}

// 模板点决定唯一输出。逐个核对业务点、来源和绑定修订，不允许只保留已绑成员。
export function temperaturePoint(directory,group,comparison){
  const {before,missing,bindingChanges}=comparison;
  const {template,stream,ref,members,bindings}=before;
  check(!missing.length&&!bindingChanges.length&&members.length===2&&group.members.length===2);
  const {spaceId,...source}=streamRef(stream.ref,directory.spaceId);
  check(ref.spaceId===spaceId&&ref.groupId===group.groupId&&template.pointCode==='de'
    &&template.type.kind==='primitive'&&template.type.data==='FLOAT64'&&template.unit==='℃');
  const field=pointFields(stream.fields).find(row=>row.pointCode===template.pointCode);
  check(field?.fieldPath==='properties.de'&&field.type==='FLOAT64'&&field.unit==='℃');
  const assets=new Map(directory.assets.map(asset=>[asset.assetId,asset]));
  for(const id of members){
    const asset=assets.get(id);
    const point=asset?.points.find(p=>p.templatePointId===template.templatePointId);
    const binding=bindings[id];
    check(group.members.includes(id)&&point?.pointCode===field.pointCode&&point.type===field.type&&point.unit===field.unit
      &&point.businessPointId===binding.businessPointId&&binding.fieldPath===field.fieldPath
      &&bindingMatches(point.binding,{...binding,stream:stream.ref})&&point.binding.bindingRevision===binding.bindingRevision);
  }
  return {input:{...source,fieldPath:field.fieldPath,templatePointId:template.templatePointId,snapshot:ref},
    associate:{groupId:ref.groupId,members,snapshot:ref}};
}

export function sampleNodes(items,space,point=null){
  const options=sampleOptions(items);
  return stages.map(({type},index)=>{
    const item=items[index];
    if(!options[index].items.includes(item))throw new Error('样本包不匹配');
    const config={...guides[item.packageDigest].example,...[point?.input,point?.associate][index]};
    if(config.snapshot&&config.snapshot.spaceId!==space)throw new Error('样本不属于当前空间');
    return {nodeId:crypto.randomUUID(),operatorType:type,packageDigest:item.packageDigest,
      catalogGeneration:item.catalogGeneration,configJson:canonicalWireValue(config)};
  });
}

const stageOf=node=>stages.findIndex(stage=>stage.type===node?.operatorType);
const samePort=(a,b)=>a.nodeId===b.nodeId&&a.portId===b.portId;

// 三种交互共用约束。只预检已知均温端口，不把展示用的包清单当作解析回执。
export function connectionError(graph,from,to){
  const source=stageOf(graph.nodes.find(n=>n.nodeId===from.nodeId));
  const target=stageOf(graph.nodes.find(n=>n.nodeId===to.nodeId));
  const knownSource=stages[source]?.output===from.portId;
  const knownTarget=stages[target]?.input===to.portId;
  if(knownSource&&knownTarget&&target!==source+1){
    if(source===0&&target===2)return 'reading 是单值读数，缺少成员集合 members。请先连接成员关联的 sample 输入。';
    return '端口事件不匹配，请按数据输入、成员关联、集合均值、结果输出的顺序连接。';
  }
  if(graph.edges.some(e=>(knownSource&&samePort(e.from,from))||(knownTarget&&samePort(e.to,to))))
    return '该端口只能连接一次，请先删除已有连线。';
  return '';
}

export function recommendations(graph,analysis,from){
  const source=graph.nodes.find(n=>n.nodeId===from.nodeId);
  const index=stageOf(source);
  if(stages[index]?.output!==from.portId)return [];
  const resolved=(node,direction,portId)=>analysis.nodes?.some(row=>row.nodeId===node.nodeId&&row.packageDigest===node.packageDigest
    &&row.catalogGeneration===node.catalogGeneration
    &&row.ports.some(p=>p.direction===direction&&p.portId===portId));
  if(!resolved(source,'OUTPUT',from.portId))return [];
  const stage=stages[index+1];
  return graph.nodes.filter(n=>n.operatorType===stage.type&&resolved(n,'INPUT',stage.input)
    &&!connectionError(graph,from,{nodeId:n.nodeId,portId:stage.input}))
    .map(node=>({node,port:stage.input}));
}
