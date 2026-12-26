import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {checkTransfer,transferable,rollbackLimit} from '../../src/run/diagnostics.js';

const read=name=>JSON.parse(readFileSync(new URL('../../../docs/'+name+'.json',import.meta.url)));

test('代理实测缺少切换响应时查证原命令，旧目标仍有责任时阻止回退',()=>{
  const switched=read('transfer-report/transfer-switch');
  const previous=read('transfer-report/transfer-previous');
  const {after,commands}=switched;
  assert.equal(commands.length,1);
  assert.equal(commands[0].lose,true);
  assert.equal(commands[0].writes,1);
  assert.equal(commands[0].replay,'identical');
  assert.equal(commands[0].receipt.phase,'CONFIRMED');
  assert.equal(commands[0].receipt.effectiveVersion,'V4');
  for (const row of [after,previous.after]){
    checkTransfer(row);
    assert.equal(row.operationId,after.operationId);
    assert.equal(row.run.version,'V4');
    assert.equal(row.ROLLBACK.to,'V3');
    assert.equal(row.transfer.segments[0].deliveries[0].state,'UNKNOWN');
    assert.equal(row.transfer.partitions[0].nextPosition,'3');
    assert.match(rollbackLimit(row),/回退受限/);
    assert.equal(transferable(row,'ROLLBACK'),false);
  }
  assert.deepEqual(previous.after.transfer,after.transfer);
});

test('历史实测仅状态提交后接续保持进度，未决回执按原尝试结算',()=>{
  const run=read('point-transfer/results');
  const {old,both,settled,silent,inherited}=run;
  const lost=old.deliveries.find(d=>d.state==='UNKNOWN');
  assert.deepEqual(both.transfer.segments[0].deliveries[0],lost);
  assert.equal(transferable(both,'ROLLBACK'),false);
  const found=settled.transfer.segments[0].deliveries[0];
  assert.equal(found.state,'ACKNOWLEDGED');
  assert.equal(found.effectId,lost.effectId);
  assert.equal(found.attemptId,lost.attemptId);
  assert.equal(transferable(settled,'ROLLBACK'),true);
  let previous;
  for(const key of ['first','old','both','settled','recovered','silent','inherited','unchanged']){
    const row=run[key];
    assert.equal(row.operationId,run.operation);
    checkTransfer(row,previous);
    previous=row;
  }
  assert.deepEqual(silent.deliveries,[]);
  assert.equal(silent.transfer.nextPosition,'5');
  assert.equal(inherited.version,'V3');
  assert.equal(inherited.transfer.nextPosition,silent.transfer.nextPosition);
  assert.equal(inherited.transfer.segments.at(-1).frameDigest,silent.transfer.frameDigest);
  assert.deepEqual(inherited.members,silent.members);
  for(const [target,values] of [['A',[25,30,35]],['B',[35]]]){
    assert.deepEqual(run[target].values,values);
    assert.equal(new Set(run[target].effects).size,values.length);
  }
});
const run=read('transfer-report/results');

test('实机交接由原目标查证，回退受限与解除均可从控制记录复核',()=>{
  const receivers=read('transfer-report/receivers');
  const {old,both,settled,blockedRollback}=run;
  const lost=old.deliveries.find(d=>d.state==='UNKNOWN');
  const archived=both.transfer.segments[0].deliveries[0];
  assert.deepEqual(archived,lost);
  assert.equal(blockedRollback.operationId,old.operationId);
  assert.equal(blockedRollback.controlRevision,both.controlRevision);
  assert.equal(blockedRollback.phase,'REJECTED');
  assert.equal(blockedRollback.reason,'PREVIOUS_TARGET_UNSETTLED');
  assert.match(rollbackLimit(both),/回退受限/);
  assert.equal(transferable(both,'ROLLBACK'),false);
  const found=settled.transfer.segments[0].deliveries[0];
  assert.equal(found.state,'ACKNOWLEDGED');
  assert.equal(found.effectId,lost.effectId);
  assert.equal(found.attemptId,lost.attemptId);
  assert.equal(transferable(settled,'ROLLBACK'),true);
  assert.equal(receivers.A.queryEffectId,lost.effectId);
  assert.equal(receivers.A.queries,receivers.A.blocked+1);
  assert.equal(receivers.A.writes.filter(w=>w.attemptId===lost.attemptId).length,1);
  for(const [target,values] of [['A',[25,30,35]],['B',[35]]]){
    const writes=receivers[target].writes;
    assert.deepEqual(writes.map(w=>w.payload.meanC),values);
    assert.equal(new Set(writes.map(w=>w.effectId)).size,writes.length);
  }
});

test('实机仅状态提交、逆向接续和并发停止保持分区与控制修订边界',()=>{
  const {silent,inherited,unchanged,commands,timeout,race}=run;
  let previous;
  for(const key of ['first','old','both','settled','recovered','silent','inherited','unchanged']){
    const row=run[key];
    assert.equal(row.operationId,run.operation);
    checkTransfer(row,previous);
    previous=row;
  }
  assert.deepEqual(silent.deliveries,[]);
  const [head]=silent.transfer.partitions;
  assert.deepEqual([head.lastPosition,head.stateOnly,head.nextPosition],['4',true,'5']);
  assert.equal(inherited.version,'V3');
  assert.equal(inherited.transfer.nextPosition,head.nextPosition);
  assert.equal(inherited.transfer.segments.at(-1).frameDigest,head.frameDigest);
  assert.deepEqual(inherited.members,silent.members);
  assert.equal(transferable(unchanged,'ACTIVATE'),false);
  assert.equal(run.incompatible.refusal.reason,'POINT_STATE_INCOMPATIBLE');
  assert.equal(new Set(commands.map(c=>c.intent.requestId)).size,commands.length);
  assert.equal(commands.filter(c=>c.phase==='CONFIRMED').length,17);
  assert.deepEqual(commands.filter(c=>c.phase==='REJECTED').map(c=>c.reason).sort(),[
    'CONTROL_REVISION_CONFLICT','POINT_STATE_INCOMPATIBLE','POINT_TRANSFER_TIMEOUT',
    'PREVIOUS_TARGET_UNSETTLED','RUN_PACKAGE_REFERENCE_INACTIVE'
  ]);
  assert.equal(commands.length,22);
  const reverse=read('transfer-report/transfer-reverse');
  assert.equal(reverse.commands[0].receipt.effectiveVersion,'V3');
  assert.equal(reverse.commands[0].receipt.nextPosition,'5');
  assert.equal(timeout.final.reason,'POINT_TRANSFER_TIMEOUT');
  assert.equal(race.final.reason,'CONTROL_REVISION_CONFLICT');
  assert.equal(race.instance,'STOPPED');
});
