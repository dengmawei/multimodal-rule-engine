import test from 'node:test';
import assert from 'node:assert/strict';
import {draftPatch,reviewOutputs} from '../../src/graph/outputs/output-model.js';
import {previewOutput} from '../../src/graph/outputs/output-preview.js';
import {checkTargets} from '../../src/graph/admission.js';
import {sourceKey} from '../../src/graph/form-model.js';
import {fixture} from '../fixtures/output-sample.js';
import {meterProfiles,meterSample,pressureProfiles,pressureSample as sample} from '../fixtures/publication-sample.js';

const row = (ctx,id) => reviewOutputs(ctx).rows.find(r => r.node.nodeId === id);
const preview = (ctx,id,input=meterSample) => previewOutput(row(ctx,id),input);
const profiles = ctx => ctx.analysis.nodes[0].ports[0].publicationProfiles;
function edit(ctx,id,mutate) {
  const node = ctx.graph.nodes.find(n => n.nodeId === id);
  const config = JSON.parse(node.configJson);
  mutate(config);
  node.configJson = JSON.stringify(config);
}
function admission(ctx) {
  return checkTargets(ctx.spaceId,{graph:ctx.graph,editor:{}},ctx.analysis,ctx.targets);
}

test('发布能力只约束对应绑定，逐次、按变化和周期预估独立于合批与展示保留方式',()=>{
  const ctx = pressureProfiles();
  edit(ctx,'period',config=>Object.assign(config.publication,{retention:'LATEST',mode:'BATCH'}));
  assert.equal(admission(ctx),null);
  assert.deepEqual(reviewOutputs(ctx).rows.map(r=>previewOutput(r,sample).messages.length),[5,5,4,2]);
  const period = row(ctx,'period');
  assert.deepEqual(previewOutput(period,sample).messages.map(m=>[m.plannedAt,m.eventTime.epochSeconds]),
    [[5000,4],[10000,8]]);
  const patch = draftPatch(ctx,period,period.config,null);
  assert.equal(patch.sources[0].key,sourceKey(period.source.fields.find(f=>f.path==='delta')));
  assert.deepEqual(JSON.parse(patch.configJson).publication,
    {stage:'UPDATE',retention:'LATEST',mode:'BATCH',confirmation:'ATTEMPT'});
  assert.equal(row(ctx,'each').config.publication.retention,'ALL');
  ctx.references.period=patch.sources;
  assert.equal(reviewOutputs(ctx).blocked,false);
  profiles(ctx)[3].roles.delta='DETAIL';
  assert.equal(row(ctx,'period').staleSource,true);
});

test('上游只声明旧协议时不写新键，新旧版本互换须明确核对，撤权不显示样本',()=>{
  const legacy=fixture(), current=pressureProfiles();
  const old=row(legacy,'each');
  const before=old.node.configJson;
  assert.equal(Object.hasOwn(JSON.parse(draftPatch(legacy,old,old.config,null).configJson),'publication'),false);
  legacy.analysis=current.analysis;
  assert.match(row(legacy,'each').issues.join(),/旧修订/);
  assert.equal(old.node.configJson,before);
  delete current.analysis.nodes[0].ports[0].publicationProfiles;
  assert.match(row(current,'each').issues.join(),/未提供发布能力/);
  for (const mutate of [
    (c,p)=>p.bindingRevision='8', (c,p)=>p.packageDigest='sha256:'+'e'.repeat(64),
    (c,p)=>p.catalogGeneration='5', (c,p)=>p.allowLatest='true', (c,p)=>p.roles.delta='other',
    (c,p)=>p.confirmation='PROJECTION', (c,p)=>profiles(c).push(p),
    c=>c.targets[1].authorized=false, c=>c.targets[1].spaceId='other'
  ]) {
    const ctx=pressureProfiles();
    mutate(ctx,profiles(ctx)[1]);
    assert.deepEqual(admission(ctx).nodeIds,['each']);
    assert.equal(preview(ctx,'each',sample),null);
    assert.equal(preview(ctx,'point',sample).messages.length,5);
  }
});

test('样本与绑定须匹配当前对象、图修订、规则版本和目标修订',()=>{
  const ctx=pressureProfiles();
  for (const mutate of [
    s=>s.graph.spaceId='other',s=>s.graph.graphId='other',s=>s.graph.graphRevision='2',
    s=>s.ruleVersion='v3',s=>s.objectId='P102',s=>s.bindings[0].bindingRevision='6',
    s=>s.bindings[0].target='demo-each',s=>s.bindings.push(s.bindings[0]),s=>delete s.graph,s=>delete s.bindings
  ]) {
    const input=structuredClone(sample);
    mutate(input);
    assert.equal(preview(ctx,'point',input),null);
  }
});

test('原尝试、写入和投影证明不可互换，仅明确授权的普通目标允许按有效期跳过未发项',()=>{
  const ctx=pressureProfiles();
  profiles(ctx)[1].confirmation='WRITE';
  assert.match(row(ctx,'each').issues.join(),/确认层级/);
  edit(ctx,'each',config=>Object.assign(config.publication,
    {confirmation:'WRITE',retention:'UNTIL_EXPIRY',expiryMillis:60000}));
  assert.equal(admission(ctx),null);
  profiles(ctx)[1].expiryMillis=5000;
  assert.match(row(ctx,'each').issues.join(),/有效期/);
  for(const [usage,retention] of [['ALARM','LATEST'],['METER','LATEST'],['METER','UNTIL_EXPIRY'],
    ['ALARM','UNTIL_EXPIRY'],['GENERAL','LATEST']]){
    const ctx=pressureProfiles();
    profiles(ctx)[1].usage=usage;
    edit(ctx,'each',config=>Object.assign(config.publication,{retention,
      ...(retention==='UNTIL_EXPIRY'&&{expiryMillis:60000})}));
    assert.deepEqual(admission(ctx).nodeIds,['each']);
  }
  const point=pressureProfiles();
  edit(point,'point',c=>Object.assign(c.publication,{retention:'LATEST',mode:'BATCH',confirmation:'ATTEMPT'}));
  const issues=row(point,'point').issues.join();
  for(const message of ['最新值','发送方式','确认层级'])assert.ok(issues.includes(message));
});

test('同单位已确认量不能替代完整量，部分定稿只对状态与已确认目标可用',()=>{
  const ctx=meterProfiles();
  assert.equal(admission(ctx),null);
  const partial=structuredClone(meterSample);
  partial.results.at(-1).values.complete='100.00';
  const point=preview(ctx,'point',partial);
  assert.deepEqual(point.messages.map(m=>[m.period.resultKey,m.fields.value]),[['shift-1','100.00']]);
  assert.equal(point.currentPeriod.period.resultKey,'shift-2');
  assert.match(point.currentPeriod.reason,/完整量不可用/);
  assert.equal(point.currentPeriod.fields,undefined);
  assert.deepEqual(preview(ctx,'report').messages.map(m=>m.fields.value),['100.00','80.00']);
  assert.deepEqual(preview(ctx,'state').messages.map(m=>m.fields.value),['VERIFIED','PARTIAL']);
  edit(ctx,'point',c=>c.fields[0].source='confirmed');
  assert.match(row(ctx,'point').issues.join(),/允许的发布字段/);
  edit(ctx,'point',c=>{c.fields[0].source='complete';c.publication.stage='SNAPSHOT_AND_FINAL';});
  assert.match(row(ctx,'point').issues.join(),/完整定稿/);
  edit(ctx,'report',c=>Object.assign(c,{publish:'PERIODIC',periodMillis:5000}));
  assert.match(row(ctx,'report').issues.join(),/逐份保留/);
});

test('迟到的历史定稿不能复活本期点，逐份交付仍保留历史责任，矛盾状态不外发',()=>{
  const ctx=meterProfiles();
  const input=structuredClone(meterSample);
  const previous=input.results.shift();
  input.results.push({...previous,at:40000});
  const point=preview(ctx,'point',input);
  assert.equal(point.messages.length,0);
  assert.match(point.currentPeriod.reason,/完整量不可用/);
  const report=preview(ctx,'report',input);
  assert.deepEqual(report.messages.map(m=>m.period.resultKey),['shift-2','shift-1']);
  assert.equal(report.currentPeriod.fields.value,'80.00');
  input.results[1].values.coverage='VERIFIED';
  assert.match(preview(ctx,'state',input).currentPeriod.reason,/不一致/);
});

test('无依据时不补零，真实零可写入，未验证覆盖、非法修订和缺值不会借用上一班',()=>{
  const ctx=meterProfiles();
  for(const [completeness,resultRevision,complete,expected] of [
    ['VERIFIED','2','0.00',2],['VERIFIED','2',null,1],['AS_RECEIVED','2','0.00',1],
    ['UNAVAILABLE','2','0.00',1],['VERIFIED','02','1.00',1],['OTHER','2','1.00',1]
  ]){
    const input=structuredClone(meterSample);
    Object.assign(input.results.at(-1),{resultRevision,completeness,values:{complete,confirmed:'0.00',coverage:completeness}});
    const result=preview(ctx,'point',input);
    assert.equal(result.messages.length,expected);
    if(expected===2)assert.equal(result.currentPeriod.fields.value,'0.00');
    else assert.ok(result.currentPeriod.reason);
    if(completeness==='UNAVAILABLE'){
      assert.equal(preview(ctx,'report',input).messages.length,1);
      assert.equal(preview(ctx,'state',input).messages.at(-1).fields.value,'UNAVAILABLE');
    }
  }
});

test('定稿不被旧修订或后到过程覆盖，同值过程转定稿仍须发出，完整量失效后周期不重发',()=>{
  const ctx=meterProfiles();
  profiles(ctx)[1].usage='DISPLAY';
  edit(ctx,'report',c=>{
    c.publication.stage='SNAPSHOT_AND_FINAL';
    c.publish='ON_CHANGE';
    c.compare=['value'];
  });
  const input=structuredClone(meterSample);
  const snapshot=input.results[1];
  input.results.splice(2,0,{...snapshot,outputId:'old',resultRevision:'0',values:{confirmed:'42.00'}});
  input.results.push({...snapshot,outputId:'late',at:40000,resultRevision:'3',values:{confirmed:'50.00'}});
  const report=preview(ctx,'report',input);
  assert.deepEqual(report.messages.map(m=>[m.period.stage,m.fields.value]),
    [['FINAL','100.00'],['SNAPSHOT','80.00'],['FINAL','80.00']]);
  assert.equal(report.currentPeriod.period.resultRevision,'2');

  profiles(ctx)[1].roles={complete:'COMPLETE'};
  edit(ctx,'report',c=>{
    c.fields[0].source='complete';
    c.fields[0].role='COMPLETE';
    c.publication.stage='FINAL';
    Object.assign(c,{publish:'PERIODIC',periodMillis:5000,repeat:true});
    delete c.compare;
  });
  assert.deepEqual(preview(ctx,'report',input).messages.map(m=>m.plannedAt),[15000,20000]);
});
