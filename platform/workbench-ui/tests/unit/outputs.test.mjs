import test from 'node:test';
import assert from 'node:assert/strict';
import {fixture,sample} from '../fixtures/output-sample.js';
import {pointIntent,pointScope} from '../../src/graph/outputs/point-scope.js';
import {changePolicy,configure,draftPatch,reviewOutputs} from '../../src/graph/outputs/output-model.js';
import {previewOutput} from '../../src/graph/outputs/output-preview.js';

function patch(ctx,id,values) {
  const node = ctx.graph.nodes.find(n => n.nodeId === id);
  node.configJson = JSON.stringify({...JSON.parse(node.configJson),...values});
}
const report = (ctx,id) => reviewOutputs(ctx).rows.find(r => r.node.nodeId === id);
const preview = (ctx,id,input=sample) => previewOutput(report(ctx,id),input);

test('单泵十秒压差，虚拟点保留同值新结果，HTTP 独立 5/4/2，重复身份不重计',() => {
  const ctx = fixture();
  const input = structuredClone(sample);
  input.results.splice(3,0,input.results[2]);
  const values = id => preview(ctx,id,input).messages.map(m => m.fields.dp);
  assert.equal(reviewOutputs(ctx).blocked,false);
  assert.deepEqual(values('point'),['0.65','0.80','0.75','0.75','0.85']);
  assert.deepEqual(values('each'),values('point'));
  assert.deepEqual(values('change'),['0.65','0.80','0.75','0.85']);
  const timed = preview(ctx,'period').messages;
  assert.deepEqual(timed.map(m => [m.plannedAt,m.eventTime.epochSeconds,m.fields.dp,m.units.dp]),
    [[5000,4,'0.75','MPa'],[10000,8,'0.85','MPa']]);
  patch(ctx,'change',{compare:['dp','note']});
  assert.equal(values('change').length,5);
  ctx.targets[1].minIntervalMillis = 5000;
  assert.equal(preview(ctx,'each').messages.length,2);
  Object.assign(ctx.targets[0],{minIntervalMillis:5000,maxBytes:1});
  assert.deepEqual(preview(ctx,'point',input).messages.map(m=>[m.outputId,m.eventTime.epochSeconds]),
    [['s2',1],['s4',3],['s5',4],['s6',6],['s7',8]]);
});

test('首值前不发，周期重发保留原时间，明确失效撤销最近值，同值恢复重新比较',() => {
  const ctx = fixture();
  const input = {...sample,end:15000};
  assert.equal(preview(ctx,'period',input).messages.at(-1).eventTime.epochSeconds,8);
  patch(ctx,'period',{repeat:false});
  assert.equal(preview(ctx,'period',input).messages.length,2);
  input.results = [sample.results[3],{at:9000,outputId:'invalid',values:null},
    {...sample.results[3],at:12000,outputId:'restored'}];
  assert.deepEqual(preview(ctx,'period',input).messages.map(m => m.plannedAt),[15000]);
  assert.equal(preview(ctx,'change',input).messages.length,2);
  const missing = structuredClone(sample);
  missing.results[0].values.remark = null;
  assert.equal(preview(ctx,'change',missing).skipped.length,1);
  assert.equal(preview(ctx,'point',missing).messages.length,5);
});

test('点拒绝降频，变化比较和周期参数互斥，单目标缺映射阻止整图发布',() => {
  for (const invalid of [{compare:[]},{compare:['dp','dp']},{compare:['eventTime']},
    {periodMillis:1000},{publish:'PERIODIC',periodMillis:0},{fields:[]}]) {
    const ctx = fixture();
    patch(ctx,'change',invalid);
    assert.equal(reviewOutputs(ctx).blocked,true);
    assert.equal(preview(ctx,'change'),null);
    assert.equal(preview(ctx,'each').messages.length,5);
  }
  const ctx = fixture();
  patch(ctx,'point',{publish:'PERIODIC',periodMillis:5000});
  assert.match(report(ctx,'point').issues.join(),/逐次/);
  patch(ctx,'period',{periodMillis:-1});
  assert.match(report(ctx,'period').issues.join(),/正整数/);
  const changed = changePolicy(report(ctx,'period').config,'EVERY_RESULT');
  assert.equal('periodMillis' in changed,false);
});

test('断线、换包、撤权、跨空间、单位或目标修订变化均不得沿用旧预览',() => {
  for (const mutate of [
    ctx => ctx.graph.edges.shift(),
    ctx => ctx.graph.edges.push(ctx.graph.edges[0]),
    ctx => ctx.analysis.nodes[0].catalogGeneration='2',
    ctx => ctx.analysis.nodes[0].ports[0].fields[0].unit='Pa',
    ctx => ctx.targets[0].spaceId='another',
    ctx => ctx.targets[0].objectId='P102',
    ctx => ctx.targets[0].authorized=false,
    ctx => ctx.targets[0].bindingRevision='8',
    ctx => ctx.targets[0].bindingRevision='07',
    ctx => ctx.graph.nodes[1].configJson='{"kind":"POINT","kind":"HTTP"}'
  ]) {
    const ctx = fixture();
    mutate(ctx);
    assert.equal(preview(ctx,'point'),null);
  }
});

test('标准同名映射与草稿回传保留节点身份，不夹带目标快照或意图',() => {
  const ctx = fixture();
  const row = report(ctx,'point');
  const target = {...row.target,fields:{delta:row.target.fields.dp}};
  const config = configure(row.source,target,'v1');
  assert.equal(config.fields[0].source,'delta');
  const change = draftPatch(ctx,row,config,{create:['P061']});
  assert.equal(change.binding.nodeId,'point');
  assert.equal(change.binding.revision,'3');
  assert.deepEqual(JSON.parse(change.configJson),config);
  assert.equal(change.sources.length,1);
  assert.notEqual(row.node.configJson,change.configJson);
  ctx.references.point = draftPatch(ctx,row,row.config,null).sources;
  ctx.graph.nodes[0].catalogGeneration = ctx.analysis.nodes[0].catalogGeneration = '2';
  assert.equal(report(ctx,'point').staleSource,true);
});

test('百泵确认清单只接收缺失且兼容的对象，复用 98、新建 1、排除 1，直报不能覆盖',() => {
  const ctx = fixture(true);
  const target = ctx.targets[0], snapshot = structuredClone(target);
  assert.deepEqual(pointScope(target,ctx.intents.point).missing,['P061']);
  ctx.intents.point = pointIntent(target,['P061'],['P062']);
  const {scope,issues} = report(ctx,'point');
  assert.deepEqual(issues,[]);
  assert.deepEqual([scope.reuse.length,scope.create.length,scope.excluded.length],[98,1,1]);
  ctx.intents.point = pointIntent(target,['P061','P061'],['P062']);
  assert.match(report(ctx,'point').issues.join(),/清单已失效/);
  ctx.intents.point = pointIntent(target,['P061','P062'],[]);
  assert.deepEqual(report(ctx,'point').scope.conflict,['P062']);
  assert.equal(reviewOutputs(ctx).blocked,true);
  assert.deepEqual(target,snapshot);
  target.scopeRevision = '10';
  assert.match(report(ctx,'point').issues.join(),/修订已变/);
});

test('共用业务点目录复核候选，实例修订变化或抢先绑定阻断输出',() => {
  const ctx = fixture(true);
  const target = ctx.targets[0];
  target.templatePointId = 'dp';
  target.candidates = [{assetId:'P001',assetRevision:'2',businessPointId:'p1',status:'UNBOUND',compatible:true}];
  ctx.intents = {};
  const point = {businessPointId:'p1',templatePointId:'dp'};
  const asset = {assetId:'P001',revision:'2',points:[point]};
  ctx.directory = {spaceId:ctx.spaceId,templates:[],assets:[asset]};
  assert.deepEqual(report(ctx,'point').scope.reuse,['P001']);
  asset.revision = '3';
  assert.equal(reviewOutputs(ctx).blocked,true);
  asset.revision = '2';
  point.binding = {bindingRevision:'1',stream:{sourceInstanceId:'sample-source',streamId:'sample-stream'}};
  assert.deepEqual(report(ctx,'point').scope.conflict,['P001']);
});

test('一个数组要求明确授权、同列结构、成员和字节限额，不向单点写或静默截断',() => {
  const ctx = fixture();
  const port = ctx.analysis.nodes[0].ports[0];
  port.guidance.kinds = ['COLLECTION'];
  const spec = {type:'MEMBERS',columns:[{name:'v',type:'INT32'}]};
  port.fields = [{path:'items',...spec}];
  const target = ctx.targets[1];
  target.fields = {items:spec};
  patch(ctx,'each',{structure:'COLLECTION',fields:[{name:'items',source:'items',spec}]});
  assert.match(report(ctx,'point').issues.join(),/标量/);
  assert.match(report(ctx,'each').issues.join(),/数组能力/);
  Object.assign(target,{acceptsMembers:true,maxMembers:1,maxBytes:1000,minIntervalMillis:1000});
  const input = {...sample,results:[{...sample.results[0],values:{items:[{v:1},{v:2}]}}]};
  assert.match(preview(ctx,'each',input).skipped[0],/成员/);
  target.maxMembers = 2;
  assert.equal(preview(ctx,'each',input).messages[0].fields.items.length,2);
  target.maxBytes = 80;
  assert.equal(preview(ctx,'each',input).messages.length,0);
  assert.match(preview(ctx,'each',input).skipped[0],/报文/);
  patch(ctx,'each',{publish:'PERIODIC',periodMillis:500});
  assert.match(report(ctx,'each').issues.join(),/最小间隔/);
});
