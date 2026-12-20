import guides from '../catalog/group-temperature-guide.json' with {type:'json'};
import {restriction} from '../catalog/package-reference.js';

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

export function sampleNodes(items,space){
  const options=sampleOptions(items);
  return stages.map(({type},index)=>{
    const item=items[index];
    if(!options[index].items.includes(item))throw new Error('样本包不匹配');
    const config=guides[item.packageDigest].example;
    if(config.snapshot&&config.snapshot.spaceId!==space)throw new Error('样本不属于当前空间');
    return {nodeId:crypto.randomUUID(),operatorType:type,packageDigest:item.packageDigest,
      catalogGeneration:item.catalogGeneration,configJson:JSON.stringify(config)};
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
