import assert from 'node:assert/strict';
import {test} from 'node:test';
import {readFileSync} from 'node:fs';
import {managedRun} from '../fixtures/managed-run.mjs';
import {managedReport,requestKey} from '../../src/run/managed-transfer.js';
import {checkProjection,permits,intentFor,transferable} from '../../src/run/diagnostics.js';
import {checkRelease} from '../../src/run/release-review.js';

const read=name=>managedReport(managedRun(name),'plant');
const original=name=>readFileSync(new URL('../../../control-service/src/test/scenarios/run-transfer/'+name,import.meta.url),'utf8');
test('控制库搬移只换 p0，查证身份一致，原点内不含许可、真实尝试和证明',()=>{
  const moved=read('move'),before=read('start');
  assert.match(original('run-transfer.txt'),/p0=session2 epoch=2 p1=unchanged A1 W1 attempt1 retained/);
  assert.equal(requestKey(moved.view),requestKey(read('lost').view));
  assert.equal(read('lost').status,'结果未知');
  assert.equal(moved.status,'已确认');
  const [p0,p1]=moved.view.partitions;
  assert.deepEqual(p1,before.view.partitions[1]);
  assert.deepEqual([p0.worker,p0.epoch,p0.alarms,p0.windows,p0.pendingDelivery],['worker2','2',['A1'],['W1'],true]);
  assert.equal(p0.keys+p1.keys,16);
  assert.doesNotMatch(JSON.stringify(moved),/permit|session2|attempt1|authority|checkpoint|evidence/i);
});

test('受管回退使用新版本与零号原点，不用旧点规则回退位置或原许可',()=>{
  const merged=read('merge').view,back=read('rollback').view;
  assert.match(original('run-transfer.txt'),/merge v2 2->1 epoch=3 keys=16 rollback v3 1->2 epoch=4/);
  assert.deepEqual([merged.version,merged.partitions.length,merged.partitions[0].keys],['v2',1,16]);
  assert.equal(back.version,'v3');
  assert.deepEqual(back.partitions.map(p=>[p.epoch,p.originCommit,p.positions.in]),[['4','0','10'],['4','0','10']]);
  assert.equal(read('history').view.command.decision.version,'v1');
  assert.equal(read('history').view.version,'v3');
  assert.equal(read('stop').view.interrupted,true);
  assert.deepEqual(read('stop').view.partitions,back.partitions);
});

test('控制端各项拒绝不转成命令未知，原批、日历和交付分别提示',()=>{
  for(const [name,reason] of Object.entries({unknownCommit:'原批',window:'窗口',delivery:'未结清',alarm:'自然恢复',
    calendar:'自然日',denied:'授权',stale:'控制修订'})){
    assert.equal(read(name).status,'已拒绝');
    assert.ok(read(name).reason.includes(reason));
  }
  assert.match(original('report-transfer.txt'),/at=28800000 rejected=NO_COMMON_BOUNDARY\/NATURAL_DAY\/NATURAL_DAY/);
  assert.match(original('report-transfer.txt'),/at=86400000 accepted=SWITCH grants=4 epoch=2/);
  assert.deepEqual(read('calendar').calendars[0].views,['PRODUCTION_DAY','SHIFT']);
});

test('未授权、错版、错误决定或缺失投影均不可退回旧协议执行',()=>{
  for(const change of [
    v=>v.space='other',v=>v.run='other',v=>v.graph='other',v=>v.version='v2',v=>v.revision='3',
    v=>v.partitions.push(v.partitions[0]),v=>v.partitions[0].positions.in=10,
    v=>v.command.decision.result='START',v=>v.command.decision.version='v2',v=>v.command.decision.revision='1',
    v=>v.partitions[0].permit='forbidden',v=>v.command.confirmed=true,
    v=>v.command.worker='worker1',v=>v.command.move.partition='p1'
  ]){
    const row=managedRun('move');
    change(row.managedTransfer);
    assert.throws(()=>managedReport(row,'plant'));
  }
  const row=managedRun('lost');
  row.actions=['PAUSE','ROLLBACK'];
  assert.throws(()=>intentFor(row,'PAUSE','request'));
  assert.equal(permits(row,{action:'PAUSE'}),false);
  assert.equal(transferable(row,'ROLLBACK'),false);
  assert.throws(()=>checkRelease(row,'plant'));
  const snapshot={spaceId:'plant',sequence:'1',observedAt:row.observedAt,items:[row]};
  checkProjection('plant',snapshot);
  const next=structuredClone(snapshot);
  next.sequence='2';
  delete next.items[0].managedTransfer;
  assert.throws(()=>checkProjection('plant',next,snapshot));
});
