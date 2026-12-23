import {pointIntent} from '../../src/graph/outputs/point-scope.js';

const pressure = {type:'DECIMAL:8:2',unit:'MPa'};
const text = {type:'STRING'};
const binding = {packageDigest:'sha256:'+'a'.repeat(64),catalogGeneration:'1'};

// 与压差联验样本相同的五个独立上游结果。此处从结果边界开始，初值、其他泵和重投不计。
export const sample = {
  label:'P101 单泵压差 · 0–10 秒',objectId:'P101',sourceNode:'calculate',sourcePort:'difference',end:10000,
  results:[['s2',1,'0.65'],['s4',3,'0.80'],['s5',4,'0.75'],['s6',6,'0.75'],['s7',8,'0.85']]
    .map(([outputId,t,delta]) => ({at:t*1000,outputId,eventTime:{epochSeconds:t,nanoAdjustment:0},
      values:{delta,remark:'样本 '+outputId}}))
};

export function fixture(batch = false) {
  const ctx = {spaceId:'output-review-local',graphId:batch?'U20':'同泵压差',revision:'3',
    objectId:batch?'百泵范围':'P101',ruleVersion:'v1',targets:[],intents:{},references:{},
    graph:{nodes:[{...binding,nodeId:'calculate',operatorType:'sample.source'}],edges:[]},
    analysis:{nodes:[{...binding,nodeId:'calculate',ports:[{direction:'OUTPUT',portId:'difference',
      guidance:{kinds:['ROW'],checks:[]},fields:[{path:'delta',...pressure},{path:'remark',...text}]}]}]}};
  const entries = batch ? [['point','泵压差测点']] :
    [['point','泵压差测点'],['each','实时采集 HTTP'],['change','变化通知 HTTP'],['period','定时汇报 HTTP']];
  for (const [nodeId,label] of entries) {
    const kind = nodeId === 'point' ? 'POINT' : 'HTTP';
    const target = 'demo-'+nodeId;
    const resource = {id:target, label, authorized:true,spaceId:ctx.spaceId,objectId:ctx.objectId,
      bindingRevision:'7',kind,fields:{dp:pressure}};
    const config = {sourceNode:'calculate',sourcePort:'difference',structure:'ROW',ruleVersion:'v1',
      target,kind,bindingRevision:'7',publish:'EVERY_RESULT',fields:[{source:'delta',name:'dp',spec:pressure}]};
    if (nodeId === 'change') {
      resource.fields.note = text;
      config.fields.push({source:'remark',name:'note',spec:text});
      Object.assign(config,{publish:'ON_CHANGE',compare:['dp']});
    }
    if (nodeId === 'period') Object.assign(config,{publish:'PERIODIC',periodMillis:5000});
    ctx.targets.push(resource);
    ctx.graph.nodes.push({...binding,nodeId,operatorType:'gewu.result.publish',configJson:JSON.stringify(config)});
    ctx.graph.edges.push({edgeId:'wire-'+nodeId,from:{nodeId:'calculate',portId:'difference'},to:{nodeId,portId:'result'}});
    ctx.analysis.nodes.push({...binding,nodeId,ports:[{direction:'INPUT',portId:'result'}]});
  }
  if (batch) {
    const point = ctx.targets[0];
    point.scopeRevision = '9';
    point.candidates = Array.from({length:100},(_,i) => {
      const assetId = 'P'+String(i+1).padStart(3,'0');
      return {assetId,compatible:true,canCreate:i===60,businessPointId:i===60?null:assetId+'-dp',
        status:i===60?'MISSING':i===61?'DIRECT':'UNBOUND'};
    });
    ctx.intents.point = pointIntent(point,[],['P062']);
  }
  return ctx;
}
