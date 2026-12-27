import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import sample from '../../../workbench-service/src/test/scenarios/scenario-planning/WINDOW.json' with {type:'json'};
import {checkThreshold,firstWindow,resolveWindow,windowChanges} from '../../src/graph/window/scenario-window.js';
import {checkForm,sampled} from '../../src/graph/window/window-config.js';
import {localExample} from '../../src/graph/window/local-example.js';
import {previewSample} from '../../src/graph/window/sample-preview.js';
import {patchConfigs} from '../../src/graph/scenario-plan.js';

function panel(){
  const graph=JSON.parse(sample.edit.graphJson);
  const scope=JSON.parse(sample.edit.editorStateJson).scenarioPlan;
  const analysis={status:sample.analysisState,plan:null,nodes:structuredClone(graph.nodes),diagnostics:[]};
  return {scope,graph,analysis,scenario:structuredClone(sample.scenario)};
}
const input=name=>readFileSync(new URL('../../../build-support/local-integration/pump-samples/v2/unit-temperature-'+name+'.json',
  import.meta.url),'utf8');

test('两节点共享实际配置，按统计法清理互斥值，来源和审计终端保持原样',()=>{
  const p=panel();
  const {summary,binding}=resolveWindow(p);
  assert.equal(binding.inputs.length,2);
  assert.equal(summary.form.memberPercent,100);
  const source={nodeId:'source',configJson:'{}'};
  p.graph.nodes.unshift(source);
  p.graph.terminals.push({nodeId:'equal',portId:'out',mode:'DISCARD_AUDITED'});
  p.graph.edges.unshift({from:{nodeId:'source',portId:'out'},to:{nodeId:'window',portId:'in'}});
  const next=patchConfigs(p.graph,windowChanges(summary,{...summary.form,method:sampled,
    windowMillis:15000,minimumCoveragePercent:70,minimumSamples:2,minimumMembers:1,memberPercent:0}));
  assert.equal(next.nodes[0],source);
  assert.equal(next.edges,p.graph.edges);
  assert.equal(next.terminals,p.graph.terminals);
  const [,a,b]=next.nodes.map(n=>JSON.parse(n.configJson));
  assert.equal(a.window.metric,'SAMPLES');
  assert.equal(a.window.endMillis,'15000');
  assert.equal(a.minimumSamples,2);
  assert.equal(a.coveragePercent,100);
  assert.deepEqual(b,{...a,minimumMembers:1,memberPercent:0,relation:'unit-members'});
});

test('错边、错窗、口径、显式默认值与上游不一致均定位原关联节点',()=>{
  for(const delta of [{window:{startMillis:'1',endMillis:'10001'}},{policy:'STRICT'},{refreshMillis:0},
    {coveragePercent:90},{minimumSamples:1},{observedFromMillis:5},{field:'other'}]){
    const p=panel();
    p.graph=patchConfigs(p.graph,{equal:delta});
    const rejected=resolveWindow(p);
    assert.equal(rejected.nodeId,'equal');
    assert.equal(rejected.field,'/'+Object.keys(delta)[0]);
    assert.equal(rejected.binding,undefined);
  }
  const p=panel();
  p.graph.edges[0].from.portId='other';
  assert.equal(resolveWindow(p).field,'/ports/in');
});

test('过期预检、包和时间能力、越权清空、缺成员均不提供可编辑绑定',()=>{
  for(const change of [p=>p.scope.editSequence++,p=>p.scenario.groupRevision='7',p=>p.scenario.bindingDigest='old',
    p=>p.analysis.nodes[0].catalogGeneration='7',p=>p.scenario.clocks.equal='EVENT_TIME',
    p=>p.scenario.points.pop(),p=>p.scenario=null,p=>p.analysis.status='VALID',p=>p.scenario.status='BLOCKED']){
    const p=panel();
    change(p);
    assert.equal(resolveWindow(p).binding,undefined);
  }
});

test('周期取第一完整窗口，参与台数与比例二选一，拒绝超过 24 小时',()=>{
  const {summary,binding}=resolveWindow(panel());
  assert.equal(firstWindow({...summary,observed:1},10000),10000);
  assert.equal(firstWindow({...summary,observed:10000},10000),10000);
  assert.equal(checkForm({...summary.form,windowMillis:86400000},binding.inputs,0,0),null);
  assert.ok(checkForm({...summary.form,windowMillis:86400001},binding.inputs,0,0));
  for(const [minimumMembers,memberPercent,valid] of [[0,100,true],[1,0,true],[1,10,false],[0,0,false],[0,101,false]])
    assert.equal(checkThreshold({minimumMembers,memberPercent}),valid);
});

test('按本地文件演算，不把示例成员、有效期或结果写入场景',()=>{
  const {summary,binding}=resolveWindow(panel());
  for(const name of ['on-time','late-reading']){
    const script=localExample(input(name),binding);
    const mean=(form,policy)=>previewSample(script,form,script,policy,script.steps.at(-1)).value;
    assert.equal(mean(summary.form,'TIMELY'),name==='on-time'?28:26);
    assert.equal(mean({...summary.form,method:sampled},'TIMELY'),30);
    assert.equal(mean(summary.form,'STRICT'),28);
    script.inputs[1].validityMillis=5000;
    assert.equal(mean(summary.form,'STRICT'),null);
    assert.equal(mean({...summary.form,memberPercent:50},'STRICT'),16);
    script.inputs[1].validityMillis=15000;
    script.readings[0].value=20;
    assert.notEqual(mean(summary.form,'STRICT'),28);
  }
  assert.throws(()=>localExample(input('on-time'),{...binding,unit:'K'}));
  assert.throws(()=>localExample('{"kind":"window","kind":"window"}',binding));
  assert.ok(!JSON.stringify(windowChanges(summary,summary.form)).includes('readings'));
});
