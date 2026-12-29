import test from 'node:test';
import assert from 'node:assert/strict';
import {scenarioForm} from '../fixtures/scenario-form.mjs';
import {graphDocument} from '../../src/api/graph-api.js';
import {checkGenerated} from '../../src/graph/scenario-plan.js';
import {parseCheckpoint} from '../../src/graph/local-draft.js';
import {withTargets} from '../../src/graph/outputs/scenario-targets.js';
import {rebindAlarm} from '../../src/graph/alarm/delivery.js';

// 仅考察原文解析。占位摘要不能参与业务建图、预检或保存，受控页面用例另读真实工作台响应。
function fixture(){
  const {edit,request}=scenarioForm('ALARM',true);
  const graph=JSON.parse(edit.graphJson),editor=JSON.parse(edit.editorStateJson);
  const scope=editor.scenarioPlan;
  const source=graph.nodes.find(n=>n.nodeId==='source');
  source.operatorType='gewu.industrial.group-temperature-snapshot';
  source.configJson='{}';
  const target={id:'events',bindingRevision:'7'};
  const deliver=()=>{
    scope.targets=[{...target}];
    graph.alarmDelivery={targetId:target.id,bindingRevision:target.bindingRevision,resourceDigest:scope.bindingDigest};
    request.alarmTarget={...target};
  };
  const read=()=>checkGenerated({edit:{...edit,graphJson:JSON.stringify(graph),editorStateJson:JSON.stringify(editor)},
    diagnostics:[]},request,graphDocument).change;
  return {request,graph,editor,scope,deliver,read};
}

test('旧告警图不补外发，显式目标与四条原交换、计数审计一起回读和暂存',()=>{
  const {graph,scope,read,deliver}=fixture();
  const legacy=read();
  assert(!Object.hasOwn(legacy.graph,'alarmDelivery'));
  assert.deepEqual(legacy.graph,graph);
  deliver();
  const change=read();
  assert.deepEqual(change.graph,graph);
  const draft={...change,graphId:'g',title:'机组',revision:'2'};
  assert.deepEqual(parseCheckpoint(JSON.stringify({draft,localRevision:1})).draft,draft);
  assert.deepEqual(change.graph.terminals,legacy.graph.terminals);
  assert.deepEqual(change.graph.edges,legacy.graph.edges);
  assert.throws(()=>withTargets({scenarioPlan:scope},{nodeId:'count',portId:'out'},[],[],graph));
});

test('重选只替换事件目标，错组、改包、误接到计数或旧目标错版不得覆盖原编辑',()=>{
  const before=fixture(),after=fixture();
  before.deliver();
  const draft=before.read(),plain=after.read();
  draft.editor.layout={x:25};
  const alarm=draft.graph.nodes.find(n=>n.nodeId==='sustained-alarm');
  alarm.configJson=JSON.stringify({...JSON.parse(alarm.configJson),triggerSeconds:99});
  const next=rebindAlarm(draft,plain);
  assert.deepEqual(next.graph.nodes,draft.graph.nodes);
  assert.deepEqual(next.editor.layout,draft.editor.layout);
  assert(!Object.hasOwn(next.graph,'alarmDelivery'));
  assert.deepEqual(next.editor.scenarioPlan.targets,[]);
  assert.equal(draft.graph.alarmDelivery.bindingRevision,'7');
  for(const change of [
    x=>x.editor.scenarioPlan.selection.groupId='U03',x=>x.graph.nodes[0].catalogGeneration='999',
    x=>x.graph.terminals[0].nodeId='sustained-alarm',x=>x.graph.alarmDelivery.bindingRevision='9'
  ]){
    const invalid=structuredClone(draft);
    change(invalid);
    assert.throws(()=>rebindAlarm(invalid,plain));
  }
});

test('未请求却附送、成对绑定错位、改接计数或旧模板夹带目标均拒绝',()=>{
  for(const change of [
    x=>delete x.request.alarmTarget,x=>delete x.graph.alarmDelivery,x=>x.graph.alarmDelivery=null,
    x=>x.request.powerTarget=x.request.alarmTarget,x=>x.request.alarmTarget.bindingRevision='8',
    x=>x.graph.alarmDelivery.nodeId='count',x=>x.graph.alarmDelivery.resourceDigest='bad',
    x=>x.graph.alarmDelivery.bindingRevision=7,x=>x.graph.alarmDelivery.targetId='other',
    x=>x.scope.targets=[],x=>x.scope.targets.push({...x.scope.targets[0]}),
    x=>x.scope.selection.kind='WINDOW',x=>x.graph.nodes.pop(),x=>x.editor.publicationPanel={},
    x=>x.graph.edges.find(e=>e.edgeId==='mapping.in').from.nodeId='condition',
    x=>x.graph.nodes.find(n=>n.nodeId==='sustained-alarm').operatorType='other',
    x=>x.graph.terminals[0].nodeId='sustained-alarm',x=>x.graph.terminals.push({...x.graph.terminals[0]})
  ]){
    const f=fixture();
    f.deliver();
    change(f);
    assert.throws(f.read,String(change));
  }
});
