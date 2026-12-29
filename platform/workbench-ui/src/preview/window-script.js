import {canonicalWireValue,exactFields,identity} from './wire-values.js';
import {checkStrict,validAttachment} from '../graph/scenario-plan.js';
import {alarmNodes} from '../graph/alarm/scenario.js';

function requireMatch(ok){
  if(!ok)throw new Error('TRIAL_MATERIAL_MISMATCH');
}

// 样本键沿用冻结成员，不能把业务测点号或采集设备号当成运行时的来源键。
function projectStep(step,members){
  exactFields(step,['kind','atMillis','source','throughMillis','receivedMillis','event']);
  const {kind,atMillis:at,source,throughMillis:through,receivedMillis:received,event}=step;
  if(kind==='DATA'){
    if(members){
      const point=members.get(source);
      const report=JSON.parse(event);
      const field=point?.fieldPath?.match(/^properties\.(.+)$/)?.[1];
      requireMatch(field&&report.deviceId===point.deviceId&&Number.isSafeInteger(report.timestamp)
        &&Number.isFinite(report.properties?.[field])&&through===null&&Number.isSafeInteger(received));
      return {kind:'sample',at,point:source,sampled:report.timestamp,received,value:report.properties[field]};
    }
    const {value}=JSON.parse(event);
    const {epochSeconds,nanoAdjustment}=value.eventTime.data;
    const cell=value.payload.data.values.value;
    requireMatch(value.entityKey.data.value===source&&through===null&&Number.isSafeInteger(received)
      &&/^\d+$/.test(epochSeconds)&&Number.isInteger(nanoAdjustment)&&nanoAdjustment>=0
      &&nanoAdjustment<1e9&&nanoAdjustment%1e6===0);
    const sampled=Number(epochSeconds)*1000+nanoAdjustment/1e6;
    requireMatch(cell.kind==='null'||(cell.kind==='decimal'&&/^-?\d+(\.\d+)?$/.test(cell.data.value)));
    return {kind:'sample',at,point:source,sampled,received,value:cell.kind==='null'?null:Number(cell.data.value)};
  }
  requireMatch(event===null&&received===null);
  if(kind==='CUTOFF'||kind==='PROGRESS')return {kind:kind.toLowerCase(),at,source,through};
  requireMatch((kind==='CLOCK'||kind==='RESTART')&&source===null&&through===null);
  return {kind:kind.toLowerCase(),at};
}

// 文件只在本地解释。摘要按工作台序列化原文字节计算，输出回读必须再次核对服务端实际脚本。
// 图、授权、策略及上下游均不能由文件声明。传给服务端的只有专用计划和三个目录引用。
export async function scenarioMaterial(file,plan,graph,scenario){
  const alarm=scenario.kind==='ALARM';
  requireMatch(file.size>0&&file.size<=1048576&&(alarm||scenario.kind==='WINDOW')&&scenario.status==='PRECHECKED');
  const data=JSON.parse(await file.text());
  exactFields(data,['plan','scriptJson']);
  requireMatch(canonicalWireValue(data.plan)===canonicalWireValue(plan)&&typeof data.scriptJson==='string');
  const script=JSON.parse(data.scriptJson);
  exactFields(script,['sampleVersion','clockScriptId','expectationId','steps','expectedThrough','expected']);
  const {sampleVersion,clockScriptId,expectationId,steps,expected}=script;
  requireMatch(Array.isArray(steps)&&steps.length>0&&steps.length<=256);
  const hash=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(data.scriptJson));
  const scriptDigest='sha256:'+Array.from(new Uint8Array(hash),b=>b.toString(16).padStart(2,'0')).join('');

  const input=graph.edges.find(edge=>edge.from.nodeId==='source'&&edge.to.nodeId===(alarm?'condition':'window'));
  requireMatch(input);
  const inputs=scenario.points.map(({member,businessPointId,deviceId,fieldPath,type,unit})=>({
    sourceId:identity(member),businessPointId,deviceId,fieldPath,type,unit,from:input.from,to:input.to
  }));
  requireMatch(inputs.length&&inputs.every(point=>point.unit===inputs[0].unit));
  const refs={plan,inputs,
    scriptDigest,sampleVersion:identity(sampleVersion),clockScriptId:identity(clockScriptId),
    expectationId:identity(expectationId),expected};
  if(alarm){
    const nodes=alarmNodes(graph);
    const chain=['source','condition','sustained-alarm','mapping','count'];
    const members=new Map(inputs.map(point=>[point.sourceId,point]));
    requireMatch(validAttachment('ALARM',graph)&&nodes?.source.operatorType==='gewu.industrial.group-temperature-snapshot'
      &&nodes.count.packageDigest===plan.packageDigest&&members.size===inputs.length&&graph.edges.length===4
      &&chain.slice(1).every((id,i)=>graph.edges.some(e=>e.from.nodeId===chain[i]&&e.from.portId==='out'
        &&e.to.nodeId===id&&e.to.portId==='in'))
      &&chain.slice(2).every(id=>JSON.parse(nodes[id].configJson).policy==='STRICT')&&checkStrict(graph,scenario));
    return {...refs,policy:'STRICT',unit:'alarm-count',output:{nodeId:'count',portId:'out'},downstream:[],
      steps:steps.map(step=>projectStep(step,members))};
  }
  const edges=graph.edges.filter(edge=>edge.from.nodeId==='window');
  const configs=graph.nodes.filter(node=>node.nodeId!=='source').map(node=>JSON.parse(node.configJson));
  const policy=configs[0].policy;
  requireMatch(edges.length===1&&edges[0].to.nodeId==='equal'&&configs.length===2
    &&configs.every(config=>config.policy===policy)&&(policy==='TIMELY'||checkStrict(graph,scenario)));
  return {...refs,policy,unit:inputs[0].unit,output:edges[0].from,downstream:[edges[0].to],
    steps:steps.map(step=>projectStep(step))};
}

export async function windowMaterial(file,plan,graph,scenario){
  requireMatch(scenario.kind==='WINDOW');
  return scenarioMaterial(file,plan,graph,scenario);
}
