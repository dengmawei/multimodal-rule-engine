import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {energyBinding,fieldsFor,validateFields,boundCoverage} from '../../src/graph/energy/energy-config.js';
import {shiftReview} from '../../src/graph/energy/energy-sample.js';
import {patchConfigs} from '../../src/graph/scenario-plan.js';

const read=name=>readFileSync(new URL('../../../'+name,import.meta.url),'utf8');
function panel(kind){
  const {edit,scenario}=JSON.parse(read('workbench-service/src/test/scenarios/scenario-planning/'+kind+'.json'));
  const scope=JSON.parse(edit.editorStateJson).scenarioPlan;
  const graph=JSON.parse(edit.graphJson);
  return {scope,scenario,graph,base:{space:'plant'},analysis:{status:'PARTIAL',
    nodes:graph.nodes.map(n=>({...n,validationAttempt:'checked'}))}};
}

test('表计引用冻结，两支路共用差值，原始模数按字符串提交',()=>{
  const p=panel('METER');
  const original=energyBinding(p);
  assert.deepEqual(fieldsFor('shift',original),{shiftWait:0,dayWait:0});
  const modulus='123456789012345678901234.123456';
  const delta={...fieldsFor('delta',original),modulus};
  assert.equal(validateFields(delta),null);
  const updated=patchConfigs(p.graph,{delta,shift:{delayMillis:300000},day:{delayMillis:0}});
  assert.equal(JSON.parse(updated.nodes.find(n=>n.nodeId==='delta').configJson).modulus,modulus);
  assert.equal(original.delta.modulus,'NONE');
  for(const bad of ['0','0.000000','1e9','-1',modulus+'0','']){
    assert.equal(validateFields({...delta,modulus:bad}).key,'modulus');
  }
});

test('缺少当前绑定、错包、错日历、重复点位、净量、错方向、断线和时钟不符均不提供可编辑投影',()=>{
  for(const mutate of [
    p=>p.scenario=null,p=>p.scenario.status='BLOCKED',p=>p.scenario.editSequence++,
    p=>p.scenario.points[1].businessPointId=p.scenario.points[0].businessPointId,
    p=>p.scenario.points[1].unit='Wh',p=>p.scenario.calendar.publishedVersion='2',
    p=>p.scope.selection.scopeVersion='2',p=>p.base.space='other',
    p=>p.analysis.nodes[0].catalogGeneration='3',p=>p.analysis.nodes[0].packageDigest='changed',
    p=>p.graph.edges.pop(),p=>p.graph.edges[0].from.nodeId='integral',
    p=>p.graph=patchConfigs(p.graph,{day:{direction:'NET'}}),
    p=>p.graph=patchConfigs(p.graph,{delta:{multiplierOwner:'RULE'}}),
    p=>p.scenario.clocks.day='EVENT_TIME',p=>p.analysis.plan={}
  ]){
    const p=panel('METER');
    mutate(p);
    assert.equal(energyBinding(p),null,String(mutate));
  }
});

test('积分是固定窗口终值，拒接班报，偏移与原有效期分别校验',()=>{
  const p=panel('POWER');
  const fields=fieldsFor('integral',energyBinding(p));
  assert.deepEqual(fields,{periodMillis:1800000,offsetMillis:0,validForMillis:900000});
  assert.equal(validateFields({...fields,offsetMillis:1800000}).key,'offsetMillis');
  assert.equal(validateFields({...fields,validForMillis:''}).key,'validForMillis');
  assert.equal(validateFields({...fields,periodMillis:86400001}).key,'periodMillis');
  p.graph.edges.push(panel('METER').graph.edges[0]);
  assert.equal(energyBinding(p),null);
});

test('原版读取只取精确组引用，整版覆盖、倍率与总分表关系重新核实',async()=>{
  const sample=name=>JSON.parse(read('contract-json/src/test/resources/metering-calendar/v1/'+name+'.json'));
  const {scope,scenario}=panel('METER');
  const range=sample('scope'),calendar=sample('calendar-v3');
  scope.selection.scopeId='workshop';
  scope.calendar.publishedVersion='3';
  scenario.members=['A','B'];
  scenario.points=['M11','M12'].map(businessPointId=>({businessPointId}));
  scenario.periods=calendar.days.flatMap(d=>d.shifts.map((s,i)=>({...s,periodId:d.date+'.'+i})));
  const reads=[];
  const api={space:'plant',base:'/assets',client:{async call(path,method){
    assert.equal(method,'GET');
    reads.push(path);
    return path.includes('METERING_SCOPE')?range:calendar;
  }}};
  const run=()=>boundCoverage(api,scope,scenario);
  assert.equal((await run()).points.length,2);
  assert.deepEqual(reads,['/assets/metering/GROUP/U01/METERING_SCOPE/workshop/1',
    '/assets/metering/GROUP/U01/PRODUCTION_CALENDAR/line/3']);
  scenario.points.unshift({businessPointId:'M01'});
  await assert.rejects(run,{code:'INCLUDED_METER'});
  scenario.points.shift();
  scenario.periods[0].periodId='other.0';
  await assert.rejects(run,{code:'RESOURCE_VERSION_MISMATCH'});
  scenario.periods[0].periodId='2026-01-17.0';
  range.points[1].multiplierOwner='RULE';
  await assert.rejects(run,{code:'METER_SCOPE_INCOMPATIBLE'});
  calendar.ref.version='4';
  await assert.rejects(run,{code:'RESOURCE_VERSION_MISMATCH'});
});

test('四组试算逐列核对班日报归档，未知分钟独立于未分配和截止后数量',()=>{
  const rows=read('operator-examples/meter-shift/verify/reconciliation.csv').trim().split(/\r?\n/).slice(1);
  assert.equal(rows.length,4);
  for(const line of rows){
    const [name,...columns]=line.split(',');
    const r=shiftReview(name.replace('shifts-',''),5);
    const quantity=reason=>r.details.find(d=>d.reason===reason)?.amount??null;
    assert.deepEqual([...r.rows.map(s=>s.confirmed),r.confirmed,quantity('未分配'),quantity('截止后确认'),
      1440-r.dayMinutes||null,r.dayConfirmed,r.dayComplete],columns.map(s=>s===''?null:Number(s)));
  }
});
