import {canonicalWireValue,exactFields,identity} from './wire-values.js';
import {checkStrict,validAttachment} from '../graph/scenario-plan.js';
import {alarmNodes} from '../graph/alarm/scenario.js';

function requireMatch(ok){
  if(!ok)throw new Error('TRIAL_MATERIAL_MISMATCH');
}

// 样本键沿用冻结成员，不能把业务测点号或采集设备号当成运行时的来源键。
function projectStep(step,members,meter=false){
  exactFields(step,['kind','atMillis','source','throughMillis','receivedMillis','event']);
  const {kind,atMillis:at,source,throughMillis:through,receivedMillis:received,event}=step;
  if(kind==='DATA'){
    if(members){
      const point=members.get(source);
      const report=JSON.parse(event);
      const field=point?.fieldPath?.match(/^properties\.(.+)$/)?.[1];
      requireMatch(field&&report.deviceId===point.deviceId&&Number.isSafeInteger(report.timestamp)
        &&Number.isFinite(report.properties?.[field])&&through===null&&Number.isSafeInteger(received));
      if(meter){
        const {sampleId,meter:generation,previousSample,rollovers}=report.properties;
        requireMatch(typeof sampleId==='string'&&sampleId.trim()&&typeof generation==='string'
          &&typeof previousSample==='string'&&typeof rollovers==='string'&&/^-?\d+$/.test(rollovers));
      }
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

// 班、日两条边只读同一差值端口。客户端不从班次边界推算自然日，最终边界由服务端冻结日历核验。
function meterMaterial(graph,scenario,refs,steps){
  const {plan,inputs}=refs;
  const nodes=Object.fromEntries(graph.nodes.map(node=>[node.nodeId,node]));
  const points=new Map(inputs.map(p=>[p.sourceId,p]));
  const {calendar,clocks}=scenario;
  requireMatch(validAttachment('METER',graph)&&graph.edges.length===3&&points.size===inputs.length
    &&nodes.source.operatorType==='gewu.industrial.counter-source'
    &&nodes.delta.operatorType==='gewu.industrial.meter-delta'&&clocks.delta==='EVENT_TIME'
    &&inputs.every(point=>point.unit==='kWh'&&point.type==='FLOAT64')&&calendar?.origin==='ASSET_INHERITED');
  const delta=JSON.parse(nodes.delta.configJson);
  const downstream=['shift','day'].map(id=>{
    const node=nodes[id],config=JSON.parse(node.configJson);
    const edge=graph.edges.find(e=>e.to.nodeId===id&&e.to.portId==='in');
    requireMatch(edge?.from.nodeId==='delta'&&edge.from.portId==='out'&&clocks[id]==='RUNTIME_CLOCK'
      &&node.operatorType==='gewu.industrial.interval-report'&&node.packageDigest===plan.packageDigest
      &&config.policy==='TIMELY'&&config.view===(id==='shift'?'SHIFT':'NATURAL_DAY')
      &&config.calendarId===calendar.resourceId&&config.calendarVersion===calendar.publishedVersion
      &&config.spaceId===plan.graph.spaceId&&calendar.spaceId===config.spaceId
      &&['scopeId','scopeVersion','spaceId','field','unit','direction'].every(k=>delta[k]===config[k]));
    return edge.to;
  });
  return {...refs,policy:'STRICT',unit:'meter-report',output:{nodeId:'delta',portId:'out'},downstream,
    steps:steps.map(step=>projectStep(step,points,true))};
}

// 文件只在本地解释。摘要按工作台序列化原文字节计算，输出回读必须再次核对服务端实际脚本。
// 图、授权、策略及上下游均不能由文件声明。传给服务端的只有专用计划和三个目录引用。
export async function scenarioMaterial(file,plan,graph,scenario){
  const alarm=scenario.kind==='ALARM',meter=scenario.kind==='METER';
  requireMatch(file.size>0&&file.size<=1048576&&(alarm||meter||scenario.kind==='WINDOW')&&scenario.status==='PRECHECKED');
  const data=JSON.parse(await file.text());
  exactFields(data,['plan','scriptJson']);
  requireMatch(canonicalWireValue(data.plan)===canonicalWireValue(plan)&&typeof data.scriptJson==='string');
  const script=JSON.parse(data.scriptJson);
  exactFields(script,['sampleVersion','clockScriptId','expectationId','steps','expectedThrough','expected']);
  const {sampleVersion,clockScriptId,expectationId,steps,expected}=script;
  requireMatch(Array.isArray(steps)&&steps.length>0&&steps.length<=256);
  const hash=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(data.scriptJson));
  const scriptDigest='sha256:'+Array.from(new Uint8Array(hash),b=>b.toString(16).padStart(2,'0')).join('');

  const input=graph.edges.find(edge=>edge.from.nodeId==='source'&&edge.to.nodeId===(alarm?'condition':meter?'delta':'window'));
  requireMatch(input);
  const inputs=scenario.points.map(({member,businessPointId,deviceId,fieldPath,type,unit})=>({
    sourceId:identity(meter?businessPointId:member),businessPointId,deviceId,fieldPath,type,unit,from:input.from,to:input.to
  }));
  requireMatch(inputs.length&&inputs.every(point=>point.unit===inputs[0].unit));
  const refs={plan,inputs,
    scriptDigest,sampleVersion:identity(sampleVersion),clockScriptId:identity(clockScriptId),
    expectationId:identity(expectationId),expected};
  if(meter)return meterMaterial(graph,scenario,refs,steps);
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
