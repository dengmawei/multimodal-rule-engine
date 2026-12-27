import {readFileSync} from 'node:fs';
import {message,index,oracle} from './window-sources.mjs';

// 从两份独立原件生成脚本和预期。正式发送与目标查证不属于隔离脚本。
const file=path=>readFileSync(new URL('../../../'+path,import.meta.url),'utf8');
const sample=name=>JSON.parse(file('build-support/local-integration/pump-samples/v2/'+name+'.json'));

export function scenario(alarm=false){
  const preview=message('preview'),plan=message('plan'),draft=preview.data.draft;
  const input=sample(alarm?'alarm-interruption':index.caseId);
  const {graph}=draft;
  if(alarm){
    graph.graphId='alarm';
    plan.data.plan.graph=graph;
    plan.data.plan.planFingerprint='sha256:'+'c'.repeat(64);
    plan.data.plan.packageDigest='sha256:'+'d'.repeat(64);
    plan.data.requiredCapabilities=['KEYED_STATE_V1','EVENT_TIME'];
    plan.data.explanation='超过 85 ℃ 持续 60 秒触发，不超过 80 ℃ 持续 30 秒恢复。缺测取消计时。';
    draft.inputs=[{...draft.inputs[0],deviceId:'U01',businessPointId:'U01.temperature',
      from:{nodeId:'points',portId:'U01.temperature'},to:{nodeId:'alarm',portId:'value'}}];
    draft.output={nodeId:'alarm',portId:'event'};
    draft.downstream=[{nodeId:'count',portId:'event'}];
  }
  const base={space:graph.spaceId,graphId:graph.graphId,revision:graph.graphRevision,localRevision:draft.editSequence};
  const analysis={status:'VALID',plan:{planFingerprint:plan.data.plan.planFingerprint}};
  const context={preview,plan,base,analysis,sources:[{sourceId:'source-1',trusted:!alarm}],saved:true,authorized:true};
  const steps=[];
  for(const action of input.actions){
    const at=action.at*1000;
    if(action.fields)steps.push({kind:'sample',at,sampled:action.sample*1000,
      point:action.local[0]+'.temperature',value:action.fields.temperature});
    else if(['deadline','timer'].includes(action.action))steps.push({kind:'clock',at});
    else if(action.action==='progress')steps.push({kind:'progress',at,source:'source-1',through:action.through*1000});
  }
  const resolved={steps,plan:plan.data.plan,sampleVersion:index.sampleVersion,
    clockScriptId:index.trialEvidence.clockScriptId,expectationId:index.expectedRef};
  if(!alarm){
    const expected=oracle().filter(r=>r.object==='U01'&&r.metric==='held'&&r.target==='business')
      .map(r=>({at:Number(r.at)*1000,key:r.result,state:r.status,
        value:r.value===''?null:Number(r.value),unit:r.unit}));
    const rows=['timely-10','complete-10','complete-12','complete-13'].map(name=>{
      const {context,result}=message(name).data;
      return {at:context.observedAtMillis,key:result.resultKey??'complete-10',
        state:result.state==='WAITING'?'WAIT':result.state,value:result.value,unit:result.unit,reason:result.reason};
    });
    return {context,resolved:{...resolved,expected},rows};
  }

  // 在重启前后保留中断样本的原计时点。此为测试替身，重启恢复仍须由 Worker 实证。
  steps.splice(4,0,{kind:'restart',at:105000});
  const expected=file('docs/pump-samples/v2/alarm-interruption.csv').trim().split(/\r?\n/).slice(1)
    .map(line=>{
      const [,,at,,,key,,,,,value,unit,state]=line.split(',');
      return {at:Number(at)*1000,key,state,value:unit==='event'?value:value===''?null:Number(value),unit};
    });
  const rows=[
    [0,'trigger-0','START',90],[40,'trigger-0','CANCEL',null],[50,'trigger-50','START',89],
    [110,'E1','FINAL','trigger'],[130,'recover-130','START',79],[150,'recover-130','CANCEL',null],
    [170,'recover-170','START',79],[200,'E2','FINAL','recover']
  ].map(([at,key,state,value])=>({at:at*1000,key,state,value,unit:state==='FINAL'?'event':'℃'}));
  return {context,resolved:{...resolved,expected,sampleVersion:'alarm-interruption.v2',
    clockScriptId:'alarm-restart-105',expectationId:'alarm-interruption.v2.csv'},rows};
}
