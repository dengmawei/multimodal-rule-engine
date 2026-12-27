import windowDraft from '../../../contract-json/src/test/resources/workbench/v2/window.json' with {type:'json'};
import runtime from '../../../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json' with {type:'json'};

// 从工作台样本沿用身份与字段，从运行向量沿用时间枚举。图分析扩展为独立固定响应，绝不注入正式入口。
export const sample=windowDraft.data;
export const catalog=['测点输入','等权窗口','温度输出'].map((displayName,i)=>({
  packageDigest:'sha256:'+String(i+1).repeat(64),operationId:'pkg-'+i,packageId:'op-'+i,packageVersion:'2.0.0',
  operatorType:['asset.input','sample.window','sample.output'][i],catalogGeneration:'3',state:'AVAILABLE',displayName
}));
export function graphFixture(){
  const configs=[{snapshot:sample.objectId,roles:sample.inputs.map(p=>({id:p.businessPointId,unit:p.unit}))},
    {windowMillis:sample.windowMillis,validityMillis:sample.validityMillis},{}];
  const nodes=['points','window','outputs'].map((nodeId,i)=>{
    const {operatorType,packageDigest,catalogGeneration}=catalog[i];
    return {nodeId,operatorType,packageDigest,catalogGeneration,configJson:JSON.stringify(configs[i])};
  });
  const edges=sample.inputs.map(({from,to},i)=>({edgeId:'pump-'+i,from,to}));
  edges.push({edgeId:'mean',from:sample.output,to:sample.downstream[0]});
  return {nodes,edges,terminals:[]};
}
export function analysis(graph,progress=runtime.waiting.progressSource){
  const roles=JSON.parse(graph.nodes[0].configJson).roles;
  const guidance={kinds:['INPUT'],requirements:[],min:1,max:1,checks:[]};
  const output=(portId,unit)=>({portId,direction:'OUTPUT',fields:[{path:'/temperature',unit,type:'FLOAT64'}]});
  const input=(portId,displayName)=>({portId,direction:'INPUT',guidance,displayName});
  const points=roles.map(r=>output(r.id,r.unit));
  const sources=sample.inputs.map(p=>input(p.to.portId,p.deviceId+' 轴温'));
  const ports=[points,[...sources,output('mean',runtime.unit)],[input('temperature','机组温度')]];
  const nodes=graph.nodes.map((node,i)=>({...node,validationAttempt:'check',normalizedConfigJson:node.configJson,ports:ports[i]}));
  nodes[0].pointOptions={snapshot:sample.objectId,roles:sample.inputs.map((p,i)=>({
    id:p.businessPointId,label:runtime.samples[i].object+' 轴温',unit:p.unit
  }))};
  const inputs=graph.edges.filter(e=>e.to.nodeId==='window');
  nodes[1].branchTime={maxWaitMillis:'60000',timeSources:[
    {timeSource:runtime.samples[0].reading.timeSource,inputs:inputs.map(e=>({
      edgeId:e.edgeId,progressSource:e.edgeId==='pump-1'?progress:runtime.waiting.progressSource
    }))},
    {timeSource:'FIRST_RECEIPT',inputs:inputs.map(e=>({edgeId:e.edgeId,progressSource:'NONE'}))}
  ]};
  return {status:'PARTIAL',diagnostics:[],nodes};
}
