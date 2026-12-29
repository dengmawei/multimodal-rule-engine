import {test} from 'node:test';
import assert from 'node:assert/strict';
import {scenarioForm} from '../fixtures/scenario-form.mjs';
import {meterScript} from '../fixtures/meter-trial.mjs';
import {scenarioMaterial} from '../../src/preview/window-script.js';
import {openSavedTrial,readTrialDetail} from '../../src/preview/saved-trial.js';
import {bindTrial,inspectScript} from '../../src/preview/isolated-trial.js';

function fixture(){
  const {edit,scenario}=scenarioForm('METER',true);
  const graph=JSON.parse(edit.graphJson);
  const node=id=>graph.nodes.find(n=>n.nodeId===id);
  node('source').operatorType='gewu.industrial.counter-source';
  const plan={graph:{spaceId:'plant',graphId:'g',graphRevision:'1'},planFingerprint:'sha256:'+'c'.repeat(64),
    packageDigest:node('shift').packageDigest,resourceSnapshotId:'snapshot'};
  const script=meterScript(scenario.points);
  const load=()=>scenarioMaterial(new Blob([JSON.stringify({plan,scriptJson:JSON.stringify(script)})]),plan,graph,scenario);
  return {load,script,plan,graph,scenario,node};
}

test('班报和日报各自接收同一表底差值，逐点进度与分支截止不能互换',async()=>{
  const {load,plan,script}=fixture();
  const material=await load();
  const context={base:{space:'plant',graphId:'g',revision:'1',localRevision:9},saved:true,authorized:true};
  const client={call:async()=>({formatVersion:2,kind:'plan',data:{previewId:'trial',editSequence:0,plan,
    scope:'devices',requiredCapabilities:['KEYED_STATE_V1'],explanation:'表底班次与自然日'}})};
  const service=await openSavedTrial({client,context,signal:new AbortController().signal,material});
  const candidate=service.candidate(context);
  assert.deepEqual(candidate.output,{nodeId:'delta',portId:'out'});
  assert.deepEqual(candidate.downstream.map(p=>p.nodeId),['shift','day']);
  assert.ok(candidate.trusted.includes('P1.reading'));
  assert.deepEqual(candidate.cutoffs.filter(s=>s.endsWith('P1.reading')),['shift:P1.reading','day:P1.reading']);
  const resolved=service.resolve(plan,material.steps);
  const trial=bindTrial(candidate,material.steps,resolved,'meter');
  assert.equal(trial.outputMode,'ISOLATED');
  assert.equal('steps' in trial,false);
  assert.throws(()=>inspectScript([{...material.steps.find(s=>s.kind==='cutoff'),source:'P1.reading'}],candidate));
  assert.throws(()=>inspectScript([{...material.steps.find(s=>s.kind==='progress'),source:'day:P1.reading'}],candidate));
  const report={passed:true,actualOutputId:'sha256:'+'a'.repeat(64),reportId:'r'};
  const output={namespace:'trial-meter',status:'COMPLETED',expected:script.expected,actual:script.expected,
    diagnostics:[],trace:script.steps.map(s=>({...s,sampledMillis:s.event?s.atMillis:null,pending:0,nextDue:null,
      decision:s.event?'BUFFERED':s.kind}))};
  const detail={report,output,scriptDigest:material.scriptDigest,stale:false};
  assert.deepEqual(readTrialDetail(detail,report,material).rows.map(r=>r.value),script.expected.map(r=>r.value));
  output.actual=script.expected.slice(1);
  assert.throws(()=>readTrialDetail(detail,report,material));
});

test('表底试算拒绝日报串班报、缺终端、错误包、日历漂移、伪造来源及无连续性原件',async()=>{
  for(const change of [
    f=>f.graph.edges.find(e=>e.to.nodeId==='day').from.nodeId='shift',
    f=>f.graph.terminals.pop(),
    f=>f.node('day').packageDigest=f.node('delta').packageDigest,
    f=>f.scenario.calendar.publishedVersion='2',
    f=>f.scenario.clocks.shift='EVENT_TIME',
    f=>f.script.steps[0].source='P1',
    f=>f.script.steps[0].event=JSON.stringify({timestamp:0,deviceId:'dP1',properties:{reading:100}})
  ]){
    const f=fixture();
    change(f);
    await assert.rejects(f.load());
  }
});
