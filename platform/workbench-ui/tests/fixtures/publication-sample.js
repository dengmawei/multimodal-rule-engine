import {fixture,sample} from './output-sample.js';

export const pressureSample = {...sample,
  graph:{spaceId:'output-review-local',graphId:'同泵压差',graphRevision:'3'},ruleVersion:'v1',
  bindings:['point','each','change','period'].map(nodeId=>({nodeId,target:'demo-'+nodeId,bindingRevision:'7'}))};

// 工作台分析端口的固定响应，旧包样本仍按原协议独立复核。
export function pressureProfiles() {
  const ctx = fixture();
  const port = ctx.analysis.nodes[0].ports[0];
  port.publicationProfiles = ctx.targets.map((target,index) => {
    const node = ctx.graph.nodes[index+1];
    const point = target.kind === 'POINT';
    const {packageDigest,catalogGeneration} = node;
    const confirmation = point ? 'PROJECTION' : 'ATTEMPT';
    const config = JSON.parse(node.configJson);
    for (const field of config.fields) field.role = field.source === 'delta' ? 'VALUE' : 'DETAIL';
    config.publication = {stage:'UPDATE',retention:'ALL',mode:'SINGLE',confirmation};
    node.configJson = JSON.stringify(config);
    return {target:target.id,bindingRevision:target.bindingRevision,packageDigest,catalogGeneration,
      usage:point ? 'GENERAL' : 'DISPLAY',periodicResult:false,roles:{delta:'VALUE',remark:'DETAIL'},
      confirmation,allowLatest:!point,allowBatch:!point,...(!point && {expiryMillis:60000})};
  });
  return ctx;
}

const energy = {type:'DECIMAL:10:2',unit:'kWh'};
const status = {type:'STRING'};
const upstream = {nodeId:'meter',packageDigest:'sha256:'+'b'.repeat(64),catalogGeneration:'3'};
const output = {packageDigest:'sha256:'+'c'.repeat(64),catalogGeneration:'4',operatorType:'gewu.result.publish'};

export function meterProfiles() {
  const port = {direction:'OUTPUT',portId:'shift',guidance:{kinds:['ROW'],checks:[]},
    fields:[{path:'complete',...energy},{path:'confirmed',...energy},{path:'coverage',...status}],
    publicationProfiles:[]};
  const ctx = {spaceId:'meter-local',objectId:'P101',graphId:'班次用量',revision:'9',ruleVersion:'v2',
    intents:{},references:{},targets:[],graph:{nodes:[{...upstream,operatorType:'meter.source'}],edges:[]},
    analysis:{nodes:[{...upstream,ports:[port]}]}};

  for (const [nodeId,label,source,spec,roles] of [
    ['point','完整量测点','complete',energy,{complete:'COMPLETE'}],
    ['report','已确认量 HTTP','confirmed',energy,{confirmed:'CONFIRMED'}],
    ['state','覆盖状态 HTTP','coverage',status,{coverage:'STATUS'}]
  ]) {
    const point = nodeId === 'point';
    const kind = point ? 'POINT' : 'HTTP';
    const target = 'shift-'+nodeId;
    const bindingRevision = point ? '12' : '8';
    const confirmation = point ? 'PROJECTION' : 'ATTEMPT';
    const config = {sourceNode:'meter',sourcePort:'shift',structure:'ROW',ruleVersion:'v2',
      target,bindingRevision,kind,fields:[{name:'value',source,spec,role:roles[source]}],publish:'EVERY_RESULT',
      publication:{stage:'FINAL',retention:'ALL',mode:'SINGLE',confirmation}};
    ctx.targets.push({id:target,label,authorized:true,spaceId:ctx.spaceId,objectId:ctx.objectId,
      kind,bindingRevision,fields:{value:spec}});
    ctx.graph.nodes.push({...output,nodeId,configJson:JSON.stringify(config)});
    ctx.graph.edges.push({edgeId:'wire-'+nodeId,from:{nodeId:'meter',portId:'shift'},to:{nodeId,portId:'result'}});
    port.publicationProfiles.push({target,bindingRevision,packageDigest:output.packageDigest,
      catalogGeneration:output.catalogGeneration,usage:'METER',periodicResult:true,roles,confirmation,
      allowLatest:false,allowBatch:!point});
  }
  return ctx;
}

// 同一设备相邻两班，第一班完整，第二班缺交班读数，不能把已确认量 80 当成完整量。
export const meterSample = {label:'P101 · 班次用量 · 交班读数缺失',objectId:'P101',sourceNode:'meter',
  graph:{spaceId:'meter-local',graphId:'班次用量',graphRevision:'9'},ruleVersion:'v2',
  bindings:['point','report','state'].map(nodeId=>({nodeId,target:'shift-'+nodeId,bindingRevision:nodeId==='point'?'12':'8'})),
  sourcePort:'shift',end:60000,results:[
    ['shift-1','1',10,'FINAL','VERIFIED','100.00','100.00'],
    ['shift-2','1',20,'SNAPSHOT','PARTIAL','80.00',null],
    ['shift-2','2',30,'FINAL','PARTIAL','80.00',null]
  ].map(([resultKey,resultRevision,t,stage,completeness,confirmed,complete])=>({
    resultKey,resultRevision,at:t*1000,outputId:resultKey+'-'+resultRevision,
    startMillis:resultKey==='shift-1'?0:10000,endMillis:resultKey==='shift-1'?10000:30000,
    eventTime:{epochSeconds:t,nanoAdjustment:0},stage,completeness,values:{confirmed,complete,coverage:completeness}
  }))};
