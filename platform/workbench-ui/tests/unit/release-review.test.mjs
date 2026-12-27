import {test} from 'node:test';
import assert from 'node:assert/strict';
import {checkRelease,checkReview,releaseBlock,versionFields} from '../../src/run/release-review.js';
import {checkTransfer,transferable,reachedCutover} from '../../src/run/diagnostics.js';
import {continuityLimit} from '../../src/run/continuity.js';
import {calendar,reviews,release,migrating,rollback} from '../fixtures/release.mjs';

const base='sha256:'+'0'.repeat(64);
const versions=()=>({graphId:'temperature',releaseReview:release(base),
  run:{graphRevision:'7',calendar:{...calendar,version:'2'},preference:'LOW_LATENCY',targets:['A R3']}});
const draft={revision:'8'};

test('工作台 v2 全量复核原件，拒绝复用失权报告、冒用空间及矛盾判定',()=>{
  for(const review of Object.values(reviews)){
    assert.equal(checkReview(review,'demo','temperature'),review.data);
    assert.throws(()=>checkReview(review,'tenant','temperature'));
  }
  for(const [key,decision] of [['TARGET_DENIED','REUSE'],['LAYOUT','RETRIAL'],['FORMULA','KEEP']]){
    const review=structuredClone(reviews[key]);
    review.data.decision=decision;
    assert.throws(()=>checkReview(review,'demo','temperature'));
  }
});

test('候选绑定精确计划、试算、授权与上游日历原版，旧修订不复用',()=>{
  const row=versions();
  checkRelease(row,'demo');
  const [balanced,low,high,save]=row.releaseReview.choices;
  const reason=choice=>releaseBlock(row,choice,draft,base);
  assert.equal(reason(balanced),'');
  assert.match(reason(low),/试算/);
  assert.equal(reason(high),'');
  assert.match(reason(save),/写权/);
  assert.match(releaseBlock(row,balanced,{revision:'9'},base),/不一致/);
  assert.match(releaseBlock(row,balanced,draft,'other'),/不一致/);
  const fields=versionFields(row,draft,balanced);
  assert.deepEqual(fields.map(f=>f.after),['R8','A R4','均衡','line V3 · 班次']);
  assert.equal(fields[3].before,'line V2 · 班次');
  row.releaseReview.actions=['START'];
  assert.match(reason(high),/无发布权限/);
  low.reportId='new-report';
  checkRelease(row,'demo');
  low.reportId='previous-report';
  assert.throws(()=>checkRelease(row,'demo'));
});

test('重复偏好、相同计划、畸形版本及越界候选拒绝，不走旧协议兜底',()=>{
  for(const mutate of [
    x=>x[1].preference='BALANCED',
    x=>x[1].review.data.candidate.planFingerprint=x[0].review.data.candidate.planFingerprint,
    x=>x[1].review.data.candidate.graph.graphId='other',
    x=>x[1].calendar={...calendar,version:3},
    x=>x[3].review.data.target=false,
    x=>x[0].review.data.candidate.packageDigest='stale'
  ]){
    const row=versions();
    mutate(row.releaseReview.choices);
    assert.throws(()=>checkRelease(row,'demo'));
  }
  const legacy={graphId:'temperature',run:null};
  checkRelease(legacy,'demo');
  assert.equal(releaseBlock(legacy,null,draft,base),'');
  legacy.releaseReview=null;
  assert.throws(()=>checkRelease(legacy,'demo'));
});

test('变更分区数、无共同边界、旧告警、未结窗口、未核准均阻止换权',()=>{
  for(const [mutate,reason] of [
    [value=>value.mode='REPARTITION',/停写/],
    [value=>value.calendar.commonBoundary=null,/共同边界/],
    [value=>value.pending.push({kind:'ALARM',version:'V4',nodeId:'trip',reference:'A1'}),/不生成恢复/],
    [value=>value.pending.push({kind:'WINDOW',version:'V4',nodeId:'avg',reference:'morning'}),/旧版未决/],
    [value=>value.approved=false,/运维核准/]
  ]){
    const row=migrating(true);
    mutate(row.ROLLBACK.continuity);
    checkTransfer(row);
    assert.match(continuityLimit(row,'ROLLBACK'),reason);
    assert.equal(transferable(row,'ROLLBACK'),false);
  }
});

test('错代次、缺分区、进度倒挂拒绝。整组回退按阶段分区接续且保留原尝试',()=>{
  for(const mutate of [
    value=>value.ownerEpoch='1',
    value=>value.controlRevision='9',
    value=>value.partitions.pop(),
    value=>value.partitions[1].partitionId='p0',
    value=>value.partitions[0].nextPosition='55',
    value=>value.calendar.commonBoundary='08:00'
  ]){
    const row=migrating(true);
    mutate(row.ROLLBACK.continuity);
    assert.throws(()=>checkTransfer(row));
  }
  const before=migrating(true);
  checkTransfer(before);
  assert.equal(transferable(before,'ROLLBACK'),true);
  const after=rollback(before);
  checkTransfer(after,before);
  assert.deepEqual(after.transfer.partitions.map(p=>p.nextPosition),['54','38']);
  assert.equal(after.transfer.segments[0].deliveries[0].attemptId,'original-52');
  assert.equal(transferable(migrating(false),'ROLLBACK'),false);
});

test('回执后旧读副本、同代次、错版与单个落后分区不显示回退完成',()=>{
  const before=migrating(true);
  const after=rollback(before);
  const cutover={revision:'5',version:'V3',ownerEpoch:'2',partitions:before.transfer.partitions};
  assert.equal(reachedCutover(before,cutover),false);
  assert.equal(reachedCutover({...after,ownerEpoch:'2'},cutover),false);
  assert.equal(reachedCutover({...after,version:'V4'},cutover),false);
  after.transfer.partitions.reverse();
  assert.equal(reachedCutover(after,cutover),true);
  after.transfer.partitions[0].nextPosition='37';
  assert.equal(reachedCutover(after,cutover),false);
});
