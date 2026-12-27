import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {defaults, timeline, countPumps, validStudy} from '../../src/graph/alarm/study.js';
import {pumpEvents,readings} from '../../src/graph/alarm/samples.js';
import {changeChainIssues} from '../../src/graph/alarm/change-chain.js';

test('逐条对照冻结 v2 输入与独立手算表，使用生效秒而非接管秒', () => {
  const file = path => readFileSync(new URL('../../../'+path,import.meta.url),'utf8');
  const actions = name => JSON.parse(file('build-support/local-integration/pump-samples/v2/'+name+'.json'))
    .actions.filter(a => a.fields);
  const rows = name => file('docs/pump-samples/v2/'+name+'.csv')
    .trim().split(/\r?\n/).slice(1).map(line => line.split(','));
  const kind = {trigger:'TRIGGERED',recover:'RECOVERED'};
  assert.deepEqual(readings, actions('alarm-interruption').map(a => ({at:a.sample,temperature:a.fields.temperature})));
  assert.deepEqual(timeline(defaults).events,rows('alarm-interruption').filter(r => r[4] === 'alarm')
    .map(r => ({at:Number(r[2]),episodeId:r[13],eventId:r[5],transition:kind[r[10]]})));
  assert.deepEqual(pumpEvents,actions('hourly-events').map(a => ({
    at:a.sample,device:a.local[0],group:'U01',source:'pump',eventId:a.fields.event,
    episodeId:a.fields.alarm,transition:kind[a.fields.change]
  })));
  const expected = rows('hourly-events').filter(r => r[13] === 'period');
  const {windows,initial} = countPumps(defaults);
  for (const w of windows) {
    const metrics = expected.filter(r => r[5] === w.start+'-'+w.end);
    assert.deepEqual(Object.fromEntries(metrics.map(r => [r[4],Number(r[10])])),{
      inputs:w.received,unique:w.unique,triggers:w.triggered,recoveries:w.recovered,
      pumps:w.objects.length,opening:w.start ? windows[0].active.length : initial.length,closing:w.active.length
    });
  }
});

test('机组缺测分段，保持实例，开启时长与超温时长分列', () => {
  const run = timeline(defaults);
  assert.deepEqual(run.events, [
    {at:110, episodeId:'A1', eventId:'E1', transition:'TRIGGERED'},
    {at:200, episodeId:'A1', eventId:'E2', transition:'RECOVERED'}
  ]);
  assert.match(run.rows.find(r => r.at === 40).reason, /取消触发/);
  const gap = run.rows.find(r => r.at === 150);
  assert.match(gap.reason, /取消恢复/);
  assert.equal(gap.active,'A1');
  assert.equal(run.openSeconds,90);
  assert.equal(run.highSeconds,110);
  assert.equal(run.active,null);
});

test('显式零秒、85 与 80 边界，未知不能当作假', () => {
  const instant = {...defaults,triggerSeconds:0,recoverySeconds:0};
  const values = [85,86,null,85,80,90].map((temperature,at) => ({at,temperature}));
  for (const recovery of ['false','independent']) {
    const run = timeline({...instant,recovery},values,5);
    assert.deepEqual(run.events.map(e => e.at),[1,recovery === 'false' ? 3 : 4,5]);
    assert.equal(run.active,'A2');
    assert.equal(run.rows.find(r => r.at === 2).active,'A1');
  }
  assert.equal(timeline({...defaults,recovery:'false',recoverySeconds:0}).events[1].at,120);
  const same = timeline({...defaults,recovery:'false'});
  assert.deepEqual(same.rows.filter(r => r.at === 150).map(r => r.reason),['恢复','缺测，判断未知']);
});

test('成员替换重计，冲突不能切换，样本截止不补未来事件', () => {
  const run = timeline(defaults,[
    {at:0,temperature:90}, {at:30,temperature:90,membersChanged:true},
    {at:100,temperature:75}, {at:120,temperature:75,conflict:true}, {at:130,temperature:75}
  ],150);
  assert.deepEqual(run.events.map(e => e.at),[90]);
  assert.equal(run.active,'A1');
  assert.equal(run.due,160);
  assert.equal(run.openSeconds,60);
  assert.throws(() => timeline(defaults,[{at:1,temperature:90},{at:0,temperature:60}]),/INVALID_SAMPLE_TIME/);
});

test('草稿配置不接受负数、隐式零、未知版本及不稳定身份', () => {
  for (const value of [-1,0.1,null,'',false,'0',Number.MAX_SAFE_INTEGER]) {
    for (const field of ['triggerSeconds','recoverySeconds']) {
      assert.equal(validStudy({...defaults,[field]:value}),false);
    }
  }
  for (const patch of [{version:2},{identity:'episodeId'},{scope:'all'},{extra:true},{distinct:'name'}]) {
    assert.equal(validStudy({...defaults,...patch}),false);
  }
});

test('两小时重放只增加输入，整点恢复归后一窗，父窗独立去重', () => {
  for (const copies of [1,2]) {
    const {windows} = countPumps(defaults,Array(copies).fill(pumpEvents).flat().reverse());
    assert.deepEqual(windows.map(w => [w.received,w.unique,w.triggered,w.recovered,w.objects,w.active]),[
      [6*copies,5,3,2,['D1','D2'],['A2','A3']],
      [4*copies,4,1,3,['D1'],[]],
      [10*copies,9,4,5,['D1','D2'],[]]
    ]);
  }
  assert.deepEqual(countPumps({...defaults,distinct:'group'}).windows[2].objects,['U01']);
  const d2 = countPumps({...defaults,scope:'D2'});
  assert.deepEqual(d2.initial,[]);
  assert.deepEqual(d2.windows.map(w => w.objects),[['D2'],[],['D2']]);
});

test('身份先于过滤核对，冲突阻断，设备内唯一时允许跨设备同号', () => {
  const e = pumpEvents[1];
  const other = {...e,device:'D2',episodeId:'A3'};
  assert.throws(() => countPumps({...defaults,scope:'D1'},[e,other]), /EVENT_ID_CONFLICT/);
  assert.throws(() => countPumps(defaults,[e,{...e,at:3600}]), /EVENT_ID_CONFLICT/);
  assert.throws(() => countPumps(defaults,[{...e,eventId:''}]), /INVALID_EVENT/);
  assert.equal(countPumps({...defaults,identity:'device'},[e,other]).windows[0].unique,2);
});

test('仅当前修订明确匹配时改接完整判断，保留旁路与其他连线', () => {
  const nodes = ['condition.evaluate','condition.route','test.receiver'].map((operatorType,i) =>
    ({nodeId:String(i),operatorType,catalogGeneration:'1',packageDigest:'digest'+i}));
  const to = {nodeId:'2',portId:'in'};
  const from = {nodeId:'0',portId:'out'};
  const graph = {nodes,edges:[
    {edgeId:'keep',from,to:{nodeId:'1',portId:'in'}},
    {edgeId:'wrong',from:{nodeId:'1',portId:'matched'},to}
  ]};
  const guidance = {kinds:['ROW'],checks:[{...to,code:'MATCH'}],max:2};
  const analysis = {nodes:nodes.map(n => ({...n,ports:[
    {direction:'OUTPUT',portId:'out',guidance},{direction:'INPUT',portId:'in',guidance}
  ]})),diagnostics:[{edgeId:'wrong',severity:'ERROR',code:'INPUT_EVENT_INCOMPATIBLE'}]};
  const attempt = () => changeChainIssues(graph,analysis,()=>true)[0].edges;
  assert.deepEqual(attempt(),[graph.edges[0],{edgeId:'wrong',from,to}]);
  assert.equal(graph.edges[1].from.portId,'matched');
  assert.deepEqual(changeChainIssues(graph,null,()=>true),[]);
  assert.equal(changeChainIssues(graph,analysis,()=>false)[0].edges,null);
  guidance.max=1;
  assert.equal(attempt(),null);
  guidance.max=2;
  guidance.checks[0].code='EVENT_INCOMPATIBLE';
  assert.equal(attempt(),null);
  guidance.checks[0].code='MATCH';
  analysis.nodes[0].catalogGeneration='2';
  assert.equal(attempt(),null);
});
