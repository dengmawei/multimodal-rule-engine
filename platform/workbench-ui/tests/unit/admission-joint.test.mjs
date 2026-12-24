import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {checkReport} from '../../src/graph/outputs/point-dependencies.js';

const read=name=>JSON.parse(readFileSync(new URL('../../../docs/run-joint/'+name+'.json',import.meta.url)));

// 两轮隔离环境分别核对，不能以均温的回执代替压差运行或者反向拼接。
test('发布与启动各一次，未授权激活不改变运行，撤权不推进分区',()=>{
  const {decisions}=read('create');
  const {commands:[publish,start],after}=read('publish');
  const {commands,operation,waiting,deniedActivation,started,resumed,revoked,stopped}=read('progress');
  assert.deepEqual(decisions.map(d=>d.decision.code),['PUBLISHABLE','STARTABLE']);
  for (const [index,{receipt,duplicate,collision}] of [publish,start].entries()) {
    const checked=decisions[index];
    assert.equal(receipt.phase,'CONFIRMED');
    assert.equal(receipt.action,checked.phase);
    for (const field of ['graphId','graphRevision','planFingerprint']) assert.equal(receipt[field],checked[field]);
    assert.deepEqual([duplicate,collision],['same',409]);
  }
  assert.notEqual(publish.receipt.requestId,start.receipt.requestId);
  assert.equal(publish.receipt.instance,'IDLE');
  assert.equal(publish.receipt.effectiveOperation,null);
  assert.equal(start.receipt.effectiveOperation,operation);
  assert.equal(after.run.planFingerprint,publish.receipt.planFingerprint);
  assert.deepEqual([publish.writes,start.writes,start.lose,start.verified],[1,1,true,true]);
  assert.deepEqual(commands,['PAUSE','PUBLISH','RESUME','START','STOP']);
  assert.equal(deniedActivation.status,403);
  assert.equal(deniedActivation.intent.operationId,operation);
  assert.equal(deniedActivation.intent.action,'ACTIVATE');
  assert.equal(waiting.controlRevision,started.controlRevision);
  assert.equal(waiting.ownerEpoch,started.ownerEpoch);
  assert.equal(waiting.cause,'MISSING');
  assert.equal(waiting.calculation,'WAITING');
  assert.deepEqual(waiting.members.map(m=>[m.assetId,m.state]),[['P101','MISSING'],['P102','MISSING']]);
  assert.deepEqual(waiting.deliveries,[]);
  assert.equal(waiting.frames.length,0);
  assert.deepEqual(revoked.frames,resumed.frames);
  assert.equal(stopped.instance,'STOPPED');
});

test('预检只接纳同修订同写点的候选边，已绑定且没有当前值不等于未绑定',()=>{
  const {checks}=read('points');
  const reports=checks.filter(c=>c.plan&&c.status===200).map(({path,body,plan})=>[
    plan.writes[0].inputs[0].point.businessPointId,path.endsWith('?previousRequest=publish'),
    checkReport(body,plan).issues
  ]);
  assert.deepEqual(reports,[
    ['P101.unbound',true,['UNBOUND_INPUT']],
    ['P101.direct',false,['POINT_PRODUCER_CONFLICT']],
    ['P101.direct',true,[]],
    ['P101.extra',true,['DEPENDENCY_CYCLE']],
    ['P101.direct',true,['STALE_DIRECTORY']]
  ]);
  const {body}=checks.find(c=>c.path.endsWith('/P101.direct/dependencies'));
  assert.equal(body.source,'BOUND');
  assert.equal(body.activity,null);
  const {journal}=read('workers');
  assert.deepEqual(journal.committed.map(row=>[row.objectId,row.fields.value]),[['P101',0.7],['P101',0.65]]);
  assert.equal(journal.lookup,'NOT_COMMITTED');
});
