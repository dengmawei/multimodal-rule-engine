import test from 'node:test';
import assert from 'node:assert/strict';
import {GraphApi,graphDocument} from '../../src/api/graph-api.js';
import {managedSource,patchConfigs} from '../../src/graph/scenario-plan.js';
import {parseCheckpoint} from '../../src/graph/local-draft.js';
import {energyBinding} from '../../src/graph/energy/energy-config.js';
import {powerTargets,rebindPower} from '../../src/graph/energy/power-target.js';
import {scenarioForm} from '../fixtures/scenario-form.mjs';

const target={id:'energy',bindingRevision:'7'};
const audit={nodeId:'integral',portId:'out',mode:'DISCARD_AUDITED'};
// 只用于读回拒绝测试。真实页面用例的来源、终点和摘要全部取自当前服务端建图响应。
function example(http=true){
  const {request,edit,scenario}=scenarioForm('POWER');
  const graph=JSON.parse(edit.graphJson),editor=JSON.parse(edit.editorStateJson);
  const source={nodeId:'source',operatorType:'gewu.industrial.power-reading',configJson:'{}',
    packageDigest:'sha256:'+'1'.repeat(64),catalogGeneration:'1'};
  graph.nodes.push(source);
  graph.edges.push({edgeId:'integral.in',from:{nodeId:'source',portId:'out'},to:{nodeId:'integral',portId:'in'}});
  graph.terminals=[audit];
  if(http){
    request.powerTarget={...target};
    editor.scenarioPlan.targets=[{...target}];
    graph.terminals=[{...audit,mode:'HTTP_RECEIPT',targetId:'energy',bindingRevision:'7',resourceDigest:'sha256:'+'2'.repeat(64)}];
  }
  const draft={graph,editor,graphId:'g',revision:'1',title:'功率'};
  const analysis={status:'PARTIAL',diagnostics:[],nodes:[],plan:null};
  const wire=()=>({...edit,graphJson:JSON.stringify(graph),editorStateJson:JSON.stringify(editor)});
  const api=new GraphApi({checked:(r,check)=>check(r),call(path){
    if(path.endsWith('/scenario-forms'))return {edit:wire(),diagnostics:[]};
    const {graphJson,editorStateJson}=wire();
    return {graphId:'g',title:'功率',revision:'1',graphJson,editorStateJson,analysis};
  }},'plant');
  return {request,api,draft,scenario,analysis,scope:editor.scenarioPlan,graph,source,terminal:graph.terminals[0]};
}

test('功率原修订的编辑视图只认分析字段，内部发布依据不得传到页面',async()=>{
  for(const http of [false,true]){
    const {api,analysis,graph,scope}=example(http);
    for(const revision of [null,'1']){
      const opened=await api.get('g',revision);
      assert.deepEqual(opened.editor.scenarioPlan,scope);
      assert.deepEqual(opened.graph,graph);
      assert.deepEqual(opened.analysis,analysis);
      analysis.powerPublicationFingerprint='sha256:'+'a'.repeat(64);
      await assert.rejects(async()=>api.get('g',revision),/BRIDGE_SHAPE_INVALID/);
      delete analysis.powerPublicationFingerprint;
    }
  }
});

test('工作台来源只连积分入口，审计与 HTTP 分别验证建图、原修订和暂存',async()=>{
  for(const http of [false,true]){
    const {request,api,graph,draft,scope,source,scenario}=example(http);
    assert.equal(managedSource(scope,source),true);
    const result=await api.generate('g',request);
    assert.deepEqual(result.change.graph,graph);
    assert.deepEqual((await api.get('g','1')).graph,graph);
    assert.deepEqual(parseCheckpoint(JSON.stringify({draft,localRevision:2,save:null})).draft,draft);
    const analysis={status:'PARTIAL',nodes:graph.nodes.map(n=>({...n,validationAttempt:'checked'}))};
    scenario.targets=scope.targets;
    assert.equal(energyBinding({scope,graph,scenario,analysis,base:{space:'plant'}}).integral.periodMillis,1800000);
    scenario.targets=http?[]:[target];
    assert.equal(energyBinding({scope,graph,scenario,analysis,base:{space:'plant'}}),null);
  }
});

test('拒绝跨场景、错来源、断线、双终点、错目标、错修订或多余字段，不能悄悄降为审计',async()=>{
  assert.throws(()=>graphDocument(example().graph));
  for(const mutate of [
    x=>x.scope.selection.kind='WINDOW',x=>x.source.operatorType='gewu.industrial.window-reading',
    x=>x.scope.selection.roles={reading:'power'},x=>x.scope.selection.scopeId='meters',
    x=>x.source.configJson='{"groupId":"other"}',x=>x.graph.nodes.pop(),x=>x.graph.edges[0].to.portId='other',
    x=>x.graph.edges.push(x.graph.edges[0]),x=>x.graph.terminals.push(audit),x=>x.graph.terminals=[],
    x=>x.graph.terminals=[audit],x=>x.terminal.portId='wrong',x=>x.terminal.nodeId='source',
    x=>x.terminal.resourceDigest='invalid',x=>x.terminal.bindingRevision=7,x=>x.terminal.extra='x',
    x=>x.scope.targets=[],x=>x.scope.targets.push(target),x=>x.scope.targets[0].id='other',
    x=>x.scope.targets[0].bindingRevision='8',x=>x.scope.targets[0].resourceDigest=x.terminal.resourceDigest
  ]){
    const x=example();
    mutate(x);
    await assert.rejects(async()=>x.api.generate('g',x.request),String(mutate));
    await assert.rejects(async()=>x.api.get('g'),String(mutate));
    assert.throws(()=>parseCheckpoint(JSON.stringify({draft:x.draft,localRevision:1,save:null})),String(mutate));
  }
  for(const http of [true,false]){
    const x=example(http);
    if(http)delete x.request.powerTarget;
    else x.request.powerTarget=target;
    await assert.rejects(async()=>x.api.generate('g',x.request));
  }
  const wrong=example(false);
  wrong.scope.selection.kind='ALARM';
  await assert.rejects(async()=>wrong.api.get('g'));
});

test('只列本组授权的完整积分事件，检查成员、字段单位、限制和唯一身份',()=>{
  const fields={};
  for(const [type,keys] of Object.entries({STRING:['field','direction','sampleId','quality','reason'],
    TIMESTAMP:['start','end','sampleTime','validUntil'],INT64:['coveredMillis','missingMillis']})){
    for(const key of keys)fields[key]={type};
  }
  fields.area={type:'DECIMAL:38:6',unit:'kW*ms'};
  fields.full=fields.confirmed={type:'DECIMAL:30:6',unit:'kWh'};
  const row={...target,spaceId:'plant',objectId:'U01',memberIds:['B','A'],authorized:true,kind:'HTTP',fields};
  const filter=rows=>powerTargets(rows,'plant','U01',['A','B']);
  assert.deepEqual(filter([row]),[row]);
  assert.deepEqual(filter([row,{...row,bindingRevision:'8'}]),[]);
  for(const bad of [{spaceId:'other'},{objectId:'U02'},{authorized:false},{kind:'POINT'},{bindingRevision:7},
    {memberIds:['A','C']},{acceptsMembers:true},{minIntervalMillis:1},{maxMembers:2},{maxBytes:4},
    {fields:{...fields,full:{...fields.full,unit:'Wh'}}},{fields:{...fields,reason:null}}])
    assert.deepEqual(filter([{...row,...bad}]),[]);
});

test('同组重选只接收工作台新终点，保留未保存的参数和布局，绑定变化不能套用',()=>{
  const {draft}=example(false);
  draft.graph=patchConfigs(draft.graph,{integral:{periodMillis:60000,offsetMillis:1000,validForMillis:15000}});
  draft.editor.positions={integral:{x:120,y:80}};
  const fresh=example();
  const next=rebindPower(draft,fresh.draft);
  assert.equal(next.graph.nodes,draft.graph.nodes);
  assert.equal(next.editor.positions,draft.editor.positions);
  assert.deepEqual(next.editor.scenarioPlan.targets,[target]);
  assert.deepEqual(next.graph.terminals,fresh.graph.terminals);
  assert.deepEqual(draft.graph.terminals,[audit]);
  for(const mutate of [x=>x.scope.selection.groupId='other',x=>x.scope.groupRevision='2',
    x=>x.scope.bindingDigest='sha256:'+'3'.repeat(64),x=>x.source.packageDigest='sha256:'+'4'.repeat(64),
    x=>x.graph.nodes[0].catalogGeneration='9',x=>x.graph.edges=[]]){
    const result=example();
    mutate(result);
    assert.throws(()=>rebindPower(draft,result.draft),String(mutate));
  }
});
