import assert from 'node:assert/strict';

// 三列分别来自冻结输入、Chrome 保存的回读、独立服务或日志查询。动态身份先在本轮比较，再取业务值。
export const expected = {
  F1: Array.from({length:100},(_,i)=>String(i+1).padStart(3,'0')).filter(i=>i!=='062')
    .flatMap(i=>['inlet','outlet'].map(code=>'D'+i+'.'+code)),
  F2: [60,39,198,'P062'],
  F3: [['V3','1'],['V4','2'],['V3','6']],
  F4: ['P101','0.65','2','2'],
  F5: ['2','3','3','ACKNOWLEDGED','EVENT_TIME_REGRESSION'],
  F6: ['V3','G1','A','7']
};

export function batch({scope,directory,groups,draft,batch,pressure}) {
  assert.equal(batch.initial.ready,98);
  assert.deepEqual(batch.initial.issues,{P061:'OUTLET_MISSING',P062:'DIRECT_REPORT'});
  assert.equal(groups.direct,'D062.delta');
  assert.deepEqual(groups.consumers,[60,40]);
  assert.deepEqual(batch.changes.added,['P061']);
  assert.equal(batch.receipts.length,2);
  assert.notEqual(batch.receipts[0].graphId,batch.receipts[1].graphId);
  assert.deepEqual(batch.receipts[0],batch.firstReplay);
  assert.deepEqual(batch.receipts[1],batch.concurrentRetry);
  assert.ok(batch.secondWriteDenied);
  for(const r of batch.receipts) {
    assert.equal(r.sourceGraphId,draft.graphId);
    assert.equal(r.sourceRevision,draft.revision);
  }
  const bindings=scope.members.flatMap(m=>m.points.map(([id,rev])=>{
    assert.equal(rev,'1');
    assert.ok(id.startsWith(m.id+'.'));
    return 'D'+id.slice(1);
  }));
  const ids=directory.points.map(([device,code,id])=>{
    assert.equal(device+'.'+code,id);
    return id;
  });
  const plan=pressure.pressureScope;
  assert.deepEqual(plan.groups.map(g=>g.denominator),groups.consumers);
  assert.deepEqual(plan.groups.map(g=>g.producerCount),groups.producers);
  assert.equal(plan.bindingCount,groups.bindings);
  return {
    F1:[bindings.sort(),ids.sort()],
    F2:[[...scope.plans.map(p=>p.members.length),bindings.length,...scope.excluded],
        [...groups.producers,groups.bindings,...plan.excluded]]
  };
}

export function transfer({results,initial,change,reverse,receivers,directory}) {
  const states=[initial,change,reverse].map(a=>a.after);
  const controls=[results.first,results.both,results.inherited];
  // 回退后的新段没有消费新事件，核对原段最后一次仅状态提交的来源和继承位置。
  for(const row of [...controls,results.silent]) assert.equal(row.operationId,results.operation);
  for(const [row,offset] of [[results.first,'1'],[results.both,'3'],[results.silent,'4']]) {
    assert.deepEqual(row.sources,[{sourcePartition:0,offset,sourceInstance:directory.origin.sourceInstanceId}]);
  }
  assert.deepEqual(results.inherited.sources,[]);
  assert.equal(results.inherited.transfer.nextPosition,'5');
  for(const row of states) assert.equal(row.operationId,results.operation);
  const command=change.commands.find(c=>c.receipt.action==='ACTIVATE');
  assert.equal(command.lose,true);
  const logged=results.commands.filter(c=>c.intent.requestId===command.receipt.requestId);
  assert.equal(logged.length,1);
  const {intent,...decision}=logged[0];
  for (const [key,value] of Object.entries(command.receipt)) {
    assert.equal(({...intent,...decision})[key],value,'激活决定不符 '+key);
  }
  assert.equal(logged[0].phase,'CONFIRMED');
  assert.equal(logged[0].effectiveOperation,results.operation);
  assert.equal(results.incompatible.refusal.reason,'POINT_STATE_INCOMPATIBLE');
  assert.equal(results.blockedRollback.reason,'PREVIOUS_TARGET_UNSETTLED');
  assert.deepEqual(results.inherited.members,results.silent.members);
  assert.equal(results.silent.transfer.partitions[0].stateOnly,true);
  for (const [fault,reason,state] of [[results.timeout,'POINT_TRANSFER_TIMEOUT','RUNNING'],
    [results.race,'CONTROL_REVISION_CONFLICT','STOPPED']]) {
    assert.equal(fault.pending.requestId,fault.final.requestId);
    assert.equal(fault.final.reason,reason);
    assert.equal(fault.instance,state);
    assert.equal(fault.epoch,'1');
  }

  const [old]=results.old.deliveries;
  const [settled]=results.settled.transfer.segments[0].deliveries;
  assert.equal(old.state,'UNKNOWN');
  assert.deepEqual({...settled,state:'UNKNOWN',receiptId:undefined},{...old,receiptId:undefined});
  assert.equal(receivers.A.queryEffectId,old.effectId);
  assert.equal(receivers.A.queries,receivers.A.blocked+1);
  assert.deepEqual(results.recovered.frames,results.settled.frames);
  const deliveries=[...results.first.deliveries,settled,...results.settled.deliveries];
  for(const t of ['A','B']) {
    const writes=receivers[t].writes;
    const acknowledged=deliveries.filter(d=>d.targetId===t);
    assert.equal(acknowledged.length,writes.length);
    for (const [i,d] of acknowledged.entries()) {
      assert.ok(d.state==='ACKNOWLEDGED' && d.receiptId);
      for(const key of ['effectId','attemptId','payloadDigest']) assert.equal(d[key],writes[i][key]);
    }
    assert.deepEqual(writes.map(w=>w.effectId+' '+w.attemptId),results[t].puts);
    assert.deepEqual(writes.map(w=>w.payload.meanC),t==='A'?[25,30,35]:[35]);
  }
  return {F3:[states.map(r=>[r.run.version,r.ownerEpoch]),controls.map(r=>[r.version,r.ownerEpoch])]};
}

export function subscriptions({browser,round}) {
  const {committed,decisions}=round.facts.journal;
  const {detail}=browser.assets;
  const a=detail.activity;
  assert.equal(browser.viewer.detail.activity,null);
  assert.equal(committed.length,2);
  assert.equal(committed[0].fields.value,.70);
  const last=committed.at(-1), replay=decisions.at(-1);
  assert.equal(last.updateId,'sha256:'+a.eventId);
  assert.equal(Date.parse(a.sampleTime),last.eventTime.epochSeconds*1000);
  assert.equal(decisions.find(d=>d.submit==='PARTITION_FENCED').after,'NOT_COMMITTED');
  assert.equal(round.facts.projection.late,'STALE_POINT_WINDOW');
  return {F4:[[detail.point.assetId,a.value,a.position,a.epoch],
    [last.objectId,String(last.fields.value),String(replay.nextPosition),String(replay.epoch)]]};
}

export function diagnosis({browser:b,journal:j,directory}) {
  for(const [key,frame] of [['MISSING',j.second],['PENDING',j.head],['UNKNOWN',j.head],['FAILED',j.head]]) {
    assert.equal(b[key].frames[0].frameDigest,frame.frameDigest.value);
    assert.equal(b[key].runScope,frame.partition.runScope.value);
  }
  for(const [target,row] of [[b.homeReturn.target,b.MISSING],[b.receiptReturn.link,b.UNKNOWN]]) {
    assert.equal(target.space,directory.stream.ref.spaceId);
    assert.equal(target.operation,row.operationId);
    assert.equal(target.graph,row.graphId);
    assert.equal(target.event,row.eventId);
    assert.equal(target.scope,row.runScope);
    assert.equal(target.version,row.version);
    // 同一运行的缺员与回执可能只有数秒之差，返回定位必须使用各自事件的观测时刻。
    assert.ok(target.observedAt && target.node);
    assert.equal(target.observedAt,row.observedAt);
    assert.equal(target.node,row.nodeId);
    assert.equal(target.group,row.groupId);
  }
  assert.equal(b.homeReturn.query,b.MISSING.nodeId);
  assert.equal(b.homeReturn.filter,'MISSING');
  assert.equal(b.receiptReturn.range,'receipt');
  const delivery=b.UNKNOWN.deliveries[0], actual=j.progress.delivery;
  assert.equal(j.eventId,b.receiptReturn.link.event);
  assert.equal(j.failure.eventId,b.FAILED.eventId);
  assert.equal(actual.result.trigger.sourceInstance.value,directory.origin.sourceInstanceId);
  assert.equal(j.progress.receiptId.value,b.receiptId);
  assert.deepEqual(j.target.applied,[delivery.effectId]);
  assert.deepEqual(j.target['put-requests'],[delivery.effectId+' '+delivery.attemptId]);
  assert.equal(j.attemptId,delivery.attemptId);
  assert.equal(j.effectId,delivery.effectId);
  assert.equal(j.outputId,delivery.outputId);
  assert.equal(actual.payloadDigest.value,delivery.payloadDigest);
  const pos=key=>b[key].frames[0].nextPosition;
  return {
    F5:[[pos('MISSING'),pos('UNKNOWN'),pos('FAILED'),b.FAILED.delivery,
      b.FAILED.reason.match(/EVENT_TIME_REGRESSION/)?.[0]],
      [String(j.second.nextPosition),String(j.head.nextPosition),String(j.failure.before.nextPosition),
        j.progress.state,j.failure.reason]],
    F6:[[b.homeReturn.target.version,b.receiptReturn.link.group,b.receiptReturn.target,delivery.bindingVersion],
      [j.second.partition.version.value,actual.result.trigger.groupId.value,actual.target.targetId.value,
        actual.target.bindingVersion.value]]
  };
}

export function confirm(path,[browser,control]) {
  assert.deepEqual(browser,expected[path],path+' 浏览器与预期不符');
  assert.deepEqual(control,expected[path],path+' 控制或提交记录与预期不符');
}
