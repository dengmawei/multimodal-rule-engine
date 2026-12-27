import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {alarmConfig,alarmFields,alarmChanges,alarmRepair,fieldError} from '../../src/graph/alarm/scenario.js';
import {patchConfigs} from '../../src/graph/scenario-plan.js';
import {defaults,timeline} from '../../src/graph/alarm/study.js';

const sample=JSON.parse(readFileSync(new URL('../../../workbench-service/src/test/scenarios/scenario-planning/ALARM.json',import.meta.url),'utf8'));
const graph=JSON.parse(sample.edit.graphJson);
const model=alarmConfig(graph);
const initial=alarmFields(model);

test('实际表单的独立恢复与显式映射，零秒省略可选字段后再接回',()=>{
  assert.equal(model.linked,true);
  assert.equal(model.high,85);
  assert.equal(model.low,80);
  const edits=alarmChanges(model,{...initial,triggerSeconds:0,recoverySeconds:0,recovery:'',definitionVersion:'2',retentionMillis:7200000});
  const zero=patchConfigs(graph,edits);
  const updated=alarmConfig(zero);
  assert.equal(updated.linked,true);
  assert.equal(updated.mapping.definitionVersion,'2');
  assert.equal(updated.count.retentionMillis,7200000);
  assert.deepEqual(updated.count.items,model.count.items);
  assert.equal(updated.alarm.triggerSeconds,0);
  assert.equal(updated.alarm.recoverySeconds,0);
  assert.equal(Object.hasOwn(updated.alarm,'recovery'),false);
  assert.equal(zero.nodes[0],graph.nodes[0]);
  assert.equal(zero.edges,graph.edges);
  const restored=alarmConfig(patchConfigs(zero,alarmChanges(updated,{...initial,definitionVersion:'3'})));
  assert.deepEqual(restored.alarm,{...model.alarm,definitionVersion:'3'});
  assert.equal(restored.mapping.definitionVersion,'3');
  assert.equal(model.alarm.definitionVersion,'1');
  assert.throws(()=>patchConfigs(graph,{count:{policy:undefined}}),/WIRE_VALUE_INVALID/);
});

test('对象统计单独配置动作，不改次数项、窗口及告警配对',()=>{
  const patch=alarmChanges(model,{...initial,actions:'TRIGGERED,RECOVERED'});
  const next=alarmConfig(patchConfigs(graph,patch));
  assert.deepEqual(next.count.items,model.count.items.map(item=>item.method==='DISTINCT'
    ? {...item,actions:['TRIGGERED','RECOVERED']} : item));
  assert.deepEqual(next.count.window,model.count.window);
  assert.deepEqual(next.alarm,model.alarm);
  assert.throws(()=>alarmChanges(model,{...initial,actions:'DELIVERED'}));
});

test('计时变更不复用定义，事件预算与整数边界不截断',()=>{
  for(const change of [{triggerSeconds:1},{recovery:''},{definitionVersion:' '},{maxEvents:65},{maxObjects:0},
    {retentionMillis:0},{recoverySeconds:1.2},{triggerSeconds:2147483648},{recovery:'hot'}]){
    assert.ok(fieldError(model,{...initial,...change}));
    assert.throws(()=>alarmChanges(model,{...initial,...change}));
  }
  assert.equal(fieldError(model,{...initial,definitionVersion:'2',triggerSeconds:2147483647,maxEvents:64}),'');
});

test('不能隐式替代映射、覆盖未知谓词或静默改包',()=>{
  assert.equal(alarmConfig({...graph,nodes:graph.nodes.filter(n=>n.nodeId!=='mapping')}),null);
  assert.equal(alarmConfig(patchConfigs(graph,{condition:{conditions:[]}})),null);
  const bad=alarmConfig(patchConfigs(graph,{mapping:{sourceNodeId:'condition',ruleVersion:'stale'}}));
  assert.equal(bad.linked,false);
  assert.deepEqual(alarmChanges(bad,initial).mapping,model.mapping);
});

test('仅修复有当前诊断的单一缺边或错源，不拆旁路和多源',()=>{
  for(const edge of graph.edges){
    const d={severity:'ERROR',code:'SCENARIO_EDGE_MISSING',...edge.to};
    const broken={...graph,edges:graph.edges.filter(e=>e!==edge)};
    assert.equal(alarmRepair(broken,null),null);
    assert.deepEqual(alarmRepair(broken,{diagnostics:[d]}).edges.at(-1),edge);
    const wrong={...edge,from:{nodeId:'condition',portId:'matched'}};
    const malformed={...graph,edges:[...broken.edges,wrong]};
    const result={diagnostics:[{...d,code:'SCENARIO_EDGE_MISMATCH',edgeId:edge.edgeId}]};
    assert.deepEqual(alarmRepair(malformed,result).edges.at(-1),edge);
    assert.equal(alarmRepair({...graph,edges:[...graph.edges,wrong]},result),null);
  }
});

test('画布解释与持续告警包的 110/200 转换表逐时刻一致',()=>{
  const expected=readFileSync(new URL('../../../operator-examples/sustained-alarm/package/timeline.csv',import.meta.url),'utf8')
    .trim().split(/\r?\n/).slice(1);
  const run=timeline({...defaults,triggerSeconds:model.alarm.triggerSeconds,recoverySeconds:model.alarm.recoverySeconds});
  assert.deepEqual(run.rows.map(r=>[r.at,!!r.active,run.events.filter(e=>e.at<=r.at).length]),
    expected.map(line=>{const [at,,active,,n]=line.split(',');return [+at,active==='true',+n];}));
});
