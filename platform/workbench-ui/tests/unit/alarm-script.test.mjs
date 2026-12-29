import {test} from 'node:test';
import assert from 'node:assert/strict';
import {scenarioForm} from '../fixtures/scenario-form.mjs';
import {scenarioMaterial} from '../../src/preview/window-script.js';
import {openSavedTrial,readTrialDetail} from '../../src/preview/saved-trial.js';
import {bindTrial} from '../../src/preview/isolated-trial.js';

function fixture(){
  const {edit,scenario}=scenarioForm('ALARM',true);
  const graph=JSON.parse(edit.graphJson);
  graph.nodes.find(n=>n.nodeId==='source').operatorType='gewu.industrial.group-temperature-snapshot';
  const plan={graph:{spaceId:'plant',graphId:'g',graphRevision:'1'},planFingerprint:'sha256:'+'1'.repeat(64),
    packageDigest:graph.nodes.find(n=>n.nodeId==='count').packageDigest,resourceSnapshotId:'snapshot'};
  const event=JSON.stringify({timestamp:2000,deviceId:'dP1',properties:{temperature:87}});
  const script={sampleVersion:'sample',clockScriptId:'clock',expectationId:'expected',expectedThrough:3600000,
    expected:[{atMillis:62000,value:'TRIGGERED'},{atMillis:92000,value:'RECOVERED'},
      {atMillis:3600000,value:'groups=UNAVAILABLE/MISSING_OBJECT,recoveries=1/COMPLETE,transitions=2/COMPLETE,triggers=1/COMPLETE'}],
    steps:[{atMillis:3000,kind:'DATA',event,source:'P1',throughMillis:null,receivedMillis:2500}]};
  const scope=JSON.parse(edit.editorStateJson).scenarioPlan;
  const load=()=>scenarioMaterial(new Blob([JSON.stringify({plan,scriptJson:JSON.stringify(script)})]),plan,graph,scenario,scope);
  return {load,script,plan,graph,scenario,scope};
}

test('带目标告警的隔离脚本必须绑定原组、预检、映射及计数，不提供外发参数',async()=>{
  function directed(){
    const f=fixture();
    const target={id:'alarm-events',bindingRevision:'8'};
    f.scope.targets=[target];
    f.scenario.targets=[{...target}];
    f.graph.alarmDelivery={targetId:target.id,bindingRevision:target.bindingRevision,resourceDigest:f.scope.bindingDigest};
    return f;
  }
  const valid=directed(),before=structuredClone(valid.graph);
  const material=await valid.load();
  assert.deepEqual(valid.graph,before);
  assert.deepEqual(material.output,{nodeId:'count',portId:'out'});
  assert(!Object.hasOwn(material,'alarmDelivery'));
  for(const change of [
    f=>f.scope.targets=[], f=>f.scenario.targets[0].bindingRevision='9',
    f=>f.graph.alarmDelivery.resourceDigest='bad', f=>f.scenario.groupRevision='999',
    f=>f.scenario.members=['P101'], f=>f.scenario.editSequence++,
    f=>f.graph.edges.find(e=>e.to.nodeId==='mapping').from.nodeId='condition',
    f=>f.graph.terminals[0].mode='HTTP_RECEIPT', f=>f.script.alarmDelivery=f.graph.alarmDelivery
  ]){
    const invalid=directed();
    change(invalid);
    await assert.rejects(invalid.load(),String(change));
  }
});

test('机组告警按已保存修订二次核验，只提交脚本引用和计划',async()=>{
  const {load,plan}=fixture();
  const material=await load();
  const context={base:{space:'plant',graphId:'g',revision:'1',localRevision:9},saved:true,authorized:true};
  const calls=[];
  const client={call:async(path,method,body)=>{
    calls.push({path,method,body});
    if(method==='GET')return {formatVersion:2,kind:'plan',data:{previewId:'trial',editSequence:0,plan,
      scope:'count',requiredCapabilities:['KEYED_STATE_V1'],explanation:'机组告警至计数'}};
  }};
  const signal=new AbortController().signal;
  const service=await openSavedTrial({client,context,signal,material});
  const candidate=service.candidate(context);
  const resolved=service.resolve(plan,material.steps);
  const trial=bindTrial(candidate,material.steps,resolved,'trial-alarm');
  await service.submit(trial,signal);
  assert.equal(calls[0].path,'/api/workbench/spaces/plant/graphs/g/revisions/1/isolated-trial-plan');
  assert.equal(calls[1].path,'/api/workbench/spaces/plant/graphs/g/isolated-trials');
  assert.deepEqual(calls[1].body.data,{plan,request:{action:'TRIAL',base:plan.graph,requestId:'trial-alarm'},
    sampleVersion:'sample',clockScriptId:'clock',expectationId:'expected',outputMode:'ISOLATED'});
  assert.throws(()=>service.resolve(plan,[{...material.steps[0],value:88}]));
});

test('机组告警读取原报并按顺序核对转换与计数可用性',async()=>{
  const {load,script}=fixture();
  const material=await load();
  assert.deepEqual(material.steps[0],{at:3000,kind:'sample',point:'P1',sampled:2000,received:2500,value:87});
  assert.deepEqual(material.output,{nodeId:'count',portId:'out'});
  assert.equal(material.inputs[0].to.nodeId,'condition');
  const report={passed:true,actualOutputId:'sha256:'+'a'.repeat(64),reportId:'r'};
  const output={namespace:'trial-test',status:'COMPLETED',expected:script.expected,actual:script.expected,
    diagnostics:[],trace:[{...script.steps[0],sampledMillis:2000,pending:1,nextDue:null,decision:'BUFFERED'}]};
  const detail={report,output,scriptDigest:material.scriptDigest,stale:false};
  assert.deepEqual(readTrialDetail(detail,report,material).rows.map(r=>r.value),script.expected.map(r=>r.value));
  output.actual=script.expected.slice(0,2);
  assert.throws(()=>readTrialDetail(detail,report,material));
});

test('错来源、伪造均值、缺边、错终端、错包和不可信时间不能构造整图试算材料',async()=>{
  for(const change of [
    f=>f.graph.alarmDelivery={targetId:'blocked'},
    f=>f.script.steps[0].source='P2',
    f=>f.script.steps[0].event=JSON.stringify({timestamp:2000,deviceId:'dP1',properties:{meanTemperature:89}}),
    f=>f.graph.edges.shift(),
    f=>f.graph.terminals[0].nodeId='sustained-alarm',
    f=>f.plan.packageDigest=f.graph.nodes[0].packageDigest,
    f=>delete f.scenario.clocks.mapping,
    f=>f.graph.nodes.find(n=>n.nodeId==='source').operatorType='fixture.alarm'
  ]){
    const f=fixture();
    change(f);
    await assert.rejects(f.load());
  }
});
