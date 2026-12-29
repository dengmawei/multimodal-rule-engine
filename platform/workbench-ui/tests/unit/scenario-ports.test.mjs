import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {GraphApi} from '../../src/api/graph-api.js';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {scenarioForm} from '../fixtures/scenario-form.mjs';
import {alarmConfig,alarmRepair} from '../../src/graph/alarm/scenario.js';
import {energyBinding} from '../../src/graph/energy/energy-config.js';
import {checkStrict,patchConfigs,scenarios,managedSource,scenarioWire} from '../../src/graph/scenario-plan.js';

const sample=kind=>JSON.parse(readFileSync(new URL('../../../workbench-service/src/test/scenarios/scenario-planning/'+kind+'.json',import.meta.url)));
const api=handler=>new GraphApi({call:handler,checked:async(work,parse)=>parse(await work)},'plant');
const graphId='graph';
for(const kind of ['METER','ALARM','WINDOW'])test(kind+' 工作台来源、专用边和全部审计终端须一并保留',async()=>{
  const s=scenarioForm(kind,true);
  const client=api(()=>({diagnostics:[],edit:s.edit}));
  const {change}=await client.generate(graphId,s.request);
  const scope=change.editor.scenarioPlan;
  const source=change.graph.nodes.find(n=>n.nodeId==='source');
  assert.ok(managedSource(scope,source));
  assert.equal(managedSource({selection:{kind:'PRESSURE'}},source),false);
  assert.deepEqual(change.graph,JSON.parse(s.edit.graphJson));
  for(const damage of [
    g=>g.edges.pop(),g=>g.edges.at(-1).from.portId='other',g=>g.edges.at(-1).to.nodeId='source',
    g=>g.terminals.pop(),g=>g.terminals[0].nodeId='source',g=>g.terminals.push(g.terminals[0]),
    g=>g.nodes.pop(),g=>g.nodes[0].packageDigest=source.packageDigest
  ]){
    const graph=structuredClone(change.graph);
    damage(graph);
    s.edit.graphJson=JSON.stringify(graph);
    await assert.rejects(client.generate(graphId,s.request),/RESPONSE_INVALID/);
  }
});

test('换组回包不能在新选择下夹带旧组范围、日历、采样快照或目标设置',async()=>{
  for(const [kind,id,patch] of [
    ['METER','day',{calendarVersion:'2'}],['METER','delta',{scopeId:'old'}],
    ['METER','shift',{scopeVersion:'2'}],['PRESSURE','source',{snapshot:'old'}],
    ['REALTIME','source',{snapshot:'old'}]
  ]){
    const {request,edit}=scenarioForm(kind);
    const graph=patchConfigs(JSON.parse(edit.graphJson),{[id]:patch});
    const client=api(()=>({diagnostics:[],edit:{...edit,graphJson:JSON.stringify(graph)}}));
    await assert.rejects(client.generate(graphId,request),/RESPONSE_INVALID/);
  }
  const {request,edit}=scenarioForm('WINDOW',true);
  const editor=JSON.parse(edit.editorStateJson);
  const client=api(()=>({diagnostics:[],edit:{...edit,editorStateJson:JSON.stringify(editor)}}));
  editor.publicationPanel={nodeId:'equal',portId:'out',selections:[]};
  await assert.rejects(client.generate(graphId,request),/RESPONSE_INVALID/);
  delete editor.publicationPanel;
  editor.scenarioPlan.targets.push({id:'old',bindingRevision:'1'});
  await assert.rejects(client.generate(graphId,request),/RESPONSE_INVALID/);
});

test('带来源的表计保持原范围、节点验证尝试及日历约束，告警仍能按诊断补回计数边',()=>{
  const {edit,scenario}=scenarioForm('METER',true);
  const graph=JSON.parse(edit.graphJson);
  const panel={graph,scope:JSON.parse(edit.editorStateJson).scenarioPlan,base:{space:'plant'},scenario,
    analysis:{status:'PARTIAL',nodes:graph.nodes.map(n=>({...n,validationAttempt:'checked'}))}};
  assert.equal(energyBinding(panel)?.delta.scopeId,'meters');
  panel.analysis.nodes.at(-1).packageDigest='changed';
  assert.equal(energyBinding(panel),null);
  const alarm=JSON.parse(scenarioForm('ALARM',true).edit.graphJson);
  assert.equal(alarmConfig(alarm)?.linked,true);
  alarm.edges=alarm.edges.filter(e=>e.to.nodeId!=='count');
  const repair=alarmRepair(alarm,{diagnostics:[{code:'SCENARIO_EDGE_MISSING',severity:'ERROR',nodeId:'count',portId:'in'}]});
  assert.equal(repair.edges.length,4);
  assert.deepEqual(repair.edges.slice(0,-1),alarm.edges);
  alarm.terminals=[];
  assert.equal(alarmConfig(alarm),null);
});
function projected(input,snapshot){
  const {editSequence}=JSON.parse(input.editorStateJson).scenarioPlan;
  const raw=[graphId,input.expectedRevision,input.title,input.graphJson,input.editorStateJson].map(s=>s.length+':'+s).join('');
  return {graphId,saveId:input.saveId,revision:input.expectedRevision,
    inputFingerprint:'sha256:'+createHash('sha256').update(raw).digest('hex'),
    analysis:{status:snapshot.analysisState,plan:null,diagnostics:[]},scenario:{...snapshot.scenario,editSequence}};
}

test('工作台规范原文按值处理毫秒与编辑序号，数值串和转义文本不变',()=>{
  const exact='900719925474099312345';
  const raw=scenarioWire({ttl:12000,seq:10,min:0.0000001,exact,config:'{"value":12000}'});
  assert.ok(raw.includes('"ttl":1.2E+4'));
  assert.ok(raw.includes('"seq":1E+1'));
  assert.ok(raw.includes('"min":1E-7'));
  assert.equal(JSON.parse(raw).exact,exact);
  assert.equal(JSON.parse(raw).config,'{"value":12000}');
  assert.throws(()=>scenarioWire({ageMs:9007199254740992}));
});

for(const kind of Object.keys(scenarios))test(kind+' 固定请求、五字段、快照与画布编辑共用序号',async()=>{
  const s=sample(kind);
  const client=api((path,method,input)=>{
    assert.equal(method,'POST');
    if(path.endsWith('/scenario-forms')){
      assert.deepEqual(input,s.request);
      return {edit:s.edit,diagnostics:[]};
    }
    assert.equal(path,'/api/workbench/spaces/plant/graphs/graph/plan-preview');
    return projected(input,s);
  });
  const result=await client.generate(graphId,s.request);
  const editor=new GraphEditor(client,()=>{});
  editor.install({graphId,revision:'1',title:s.edit.title,editor:{},graph:{nodes:[],edges:[],terminals:[]}});
  editor.edit(result.change);
  const draft=editor.state.draft;
  const input=editor.input(draft);
  assert.equal(input.graphJson,s.edit.graphJson);
  assert.equal(JSON.parse(input.editorStateJson).scenarioPlan.editSequence,1);
  await editor.preview();
  assert.equal(editor.state.scenario.fingerprint,s.scenario.fingerprint);
  assert.equal(editor.state.analysis.status,'PARTIAL');
  assert.equal(editor.state.analysis.plan,null);
  editor.edit({editor:{...draft.editor,positions:{window:{x:12,y:34}}}});
  assert.equal(editor.state.scenario,null);
  assert.equal(editor.state.analysisCurrent,false);
  editor.edit({editor:draft.editor,graph:draft.graph});
  assert.equal(editor.state.draft.editor.scenarioPlan.editSequence,3);
  assert.equal(draft.editor.scenarioPlan.editSequence,1);
});

test('预检拒绝旧序号、错组、错指纹和冒用运行计划，绑定变化只接收阻断诊断',async()=>{
  const s=sample('WINDOW'),original=projected(s.edit,s);
  for(const mutate of [
    r=>r.scenario.editSequence++,r=>r.scenario.groupId='U02',r=>r.scenario.bindingDigest=r.inputFingerprint,
    r=>r.inputFingerprint=s.scenario.fingerprint,r=>r.scenario=null,r=>r.analysis.status='INVALID',
    r=>r.analysis.plan={planFingerprint:r.scenario.fingerprint}
  ]){
    const response=structuredClone(original);
    mutate(response);
    await assert.rejects(api(()=>response).preview(graphId,s.edit),/RESPONSE_INVALID/);
  }
  original.scenario={...original.scenario,status:'BLOCKED',bindingDigest:original.inputFingerprint,fingerprint:null};
  original.analysis={status:'INVALID',plan:null,diagnostics:[{code:'GROUP_BINDINGS_CHANGED'}]};
  const blocked=await api(()=>original).preview(graphId,s.edit);
  assert.equal(blocked.scenario.status,'BLOCKED');
});

test('时间策略须逐节点核准，迟到预检不能覆盖后续画布变更',async()=>{
  const s=sample('WINDOW');
  let reply;
  const client=api((path,method,body)=>path.endsWith('/scenario-forms')?{edit:s.edit,diagnostics:[]}:
    new Promise(resolve=>reply=()=>resolve(projected(body,s))));
  const {change}=await client.generate(graphId,s.request);
  const graph=patchConfigs(change.graph,{window:{policy:'STRICT'},equal:{policy:'STRICT'}});
  assert.equal(checkStrict(graph,s.scenario),false);
  const proof={...s.scenario,clocks:{window:'EVENT_TIME',equal:'EVENT_TIME'}};
  assert.equal(checkStrict(graph,proof),true);
  assert.equal(checkStrict(graph,{...proof,status:'BLOCKED'}),false);
  const editor=new GraphEditor(client,()=>{});
  editor.install({graphId,revision:'1',title:s.edit.title,...change});
  const running=editor.preview();
  editor.edit({graph});
  reply();
  await running;
  assert.equal(editor.state.scenario,null);
  assert.equal(editor.state.analysisCurrent,false);
  assert.ok(editor.state.review.has('equal'));
});

test('仅核对服务端附加节点的传输形状，保留审计终端，不能在建图请求中补来源',async()=>{
  const s=sample('WINDOW');
  const graph=JSON.parse(s.edit.graphJson);
  const source={...graph.nodes[0],nodeId:'source',operatorType:'fixture.shape',configJson:'{}'};
  graph.nodes.push(source);
  graph.edges.push({edgeId:'window.in',from:{nodeId:'source',portId:'out'},to:{nodeId:'window',portId:'in'}});
  graph.terminals=[{nodeId:'equal',portId:'out',mode:'DISCARD_AUDITED'}];
  const client=api(()=>({diagnostics:[],edit:{...s.edit,graphJson:JSON.stringify(graph)}}));
  const {change}=await client.generate(graphId,s.request);
  assert.ok(managedSource(change.editor.scenarioPlan,source));
  assert.deepEqual(change.graph,graph);
  assert.equal(Object.hasOwn(s.request.packages,source.operatorType),false);
  graph.terminals=[];
  await assert.rejects(client.generate(graphId,s.request));
});

test('指定保存修订回读内容不符时锁定冲突，原草稿仍可比对',async()=>{
  const s=sample('WINDOW');
  const client=api(path=>{
    if(path.endsWith('scenario-forms'))return {edit:s.edit,diagnostics:[]};
    if(path.endsWith('saves'))return {operationId:'op',saveId:'save',graphId,expectedRevision:'1',phase:'COMMITTED',
      reason:null,waitingCode:null,resultRevision:'2',analysisState:'PARTIAL'};
    assert.ok(path.endsWith('/revisions/2'));
    return {graphId,revision:'2',title:'其他标题',graphJson:s.edit.graphJson,editorStateJson:s.edit.editorStateJson,
      analysis:{status:'PARTIAL',diagnostics:[]}};
  });
  const editor=new GraphEditor(client,()=>{},()=> 'save');
  editor.install({graphId,revision:'1',title:'原件',editor:{},graph:{nodes:[],edges:[],terminals:[]}});
  editor.edit((await client.generate(graphId,s.request)).change);
  await editor.save();
  assert.equal(editor.state.error,'GRAPH_READBACK_MISMATCH');
  assert.equal(editor.state.conflict,true);
  assert.equal(editor.state.draft.title,'原件');
});
