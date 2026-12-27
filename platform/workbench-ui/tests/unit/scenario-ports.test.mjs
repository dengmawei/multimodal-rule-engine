import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {GraphApi} from '../../src/api/graph-api.js';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {checkStrict,patchConfigs,scenarios,managedSource,scenarioWire} from '../../src/graph/scenario-plan.js';

const sample=kind=>JSON.parse(readFileSync(new URL('../../../workbench-service/src/test/scenarios/scenario-planning/'+kind+'.json',import.meta.url)));
const api=handler=>new GraphApi({call:handler,checked:async(work,parse)=>parse(await work)},'plant');
const graphId='graph';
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
