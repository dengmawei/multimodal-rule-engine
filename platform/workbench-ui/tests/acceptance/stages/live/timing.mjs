import assert from 'node:assert/strict';

// FE20 的查询判定从 POST 发完起算，与输入有效期、授权到期、取样窗口相互独立。
export const postBudget=15000;

export function positiveLag({lag,signals},target) {
  return Number.isSafeInteger(lag?.items)&&lag.items>0&&
    Number.isSafeInteger(lag.oldestMillis)&&lag.oldestMillis>0&&
    Array.isArray(signals)&&signals.includes(target?'DELIVERY_LAG':'COMPUTE_LAG');
}

// 只用本轮 POST 回执中的真实 Worker 区间回核。单次请求、Worker 读数和完整响应必须同窗。
export function diagnose({mode,id,probes},dispatch,channel,hold) {
  const target=mode==='target';
  assert.ok(target||mode==='compute');
  assert.equal(dispatch.run,id);
  assert.equal(channel.run,id);
  assert.equal(channel.sent,dispatch.sent);
  const {sent,started,observed,received}=channel;
  assert.ok([sent,started,observed,received].every(Number.isSafeInteger));
  assert.ok(sent<=started&&started<observed&&observed<=received);
  const deadline=sent+postBudget;
  const millis={postToWorker:started-sent,worker:observed-started,
    workerToHeaders:received-observed,total:received-sent};
  if(target) {
    assert.ok([hold.start,hold.end,hold.heldMillis].every(Number.isSafeInteger));
    assert.ok(started<=hold.start&&hold.start<hold.end&&hold.end<=observed&&hold.heldMillis>=1500);
    Object.assign(millis,{postToHold:hold.start-sent,workerToHold:hold.start-started,
      hold:hold.end-hold.start,heldMonotonic:hold.heldMillis,releaseToWorkerEnd:observed-hold.end});
  }
  const eligibleMillis=Math.max(0,Math.min(deadline,target?hold.end:observed)-(target?hold.start:started));
  const inFlight=[],qualified=[],diagnosticOnly=[];
  for(const p of probes) {
    assert.ok([p.sent,p.received].every(Number.isSafeInteger)&&p.sent<=p.received);
    p.withinBudget=sent<=p.sent&&p.received<deadline;
    p.inWorker=started<=p.sent&&p.received<observed&&p.received<received;
    p.inChannel=p.withinBudget&&p.inWorker;
    if(target)p.inHold=hold.start<=p.sent&&p.received<=hold.end;
    p.inFlight=!!(p.status===200&&p.inWorker&&(!target||p.inHold)&&p.run===id&&
      p.node===(target?'out0':'stats')&&p.startMillis===started&&
      Number.isSafeInteger(p.observedAtMillis)&&p.sent<=p.observedAtMillis&&p.observedAtMillis<=p.received&&
      positiveLag(p,target)&&channel.origins.some(o=>
        o.stage===p.stage&&o.partition===p.partition&&o.epoch===p.owner));
    p.qualified=p.inFlight&&p.withinBudget&&p.displayed===true;
    if(p.inFlight)inFlight.push(p.index);
    if(p.inFlight&&!p.withinBudget)diagnosticOnly.push(p.index);
    if(p.qualified)qualified.push(p.index);
  }
  const gaps=[];
  if(target&&!probes.some(p=>p.inHold&&p.withinBudget))gaps.push('missed-held-window');
  if(!qualified.length)gaps.push(target?'target-backlog-and-age':'compute-queue-and-age');
  return {mode,id,sent,deadline,started,observed,received,millis,eligibleMillis,
    inFlight,diagnosticOnly,qualified,gaps};
}

export function verifyClearance(window,revoke,cleared,id) {
  assert.equal(revoke.run,id);
  assert.equal(revoke.result,'INTERRUPTED');
  assert.equal(revoke.receipt.requestId,'revoke');
  assert.equal(revoke.receipt.operation,'REVOKE');
  assert.equal(revoke.receipt.result,revoke.result);
  assert.equal(revoke.receipt.atDecision.interrupted,true);
  assert.ok(window.beforeClick<=window.sent&&window.sent<=revoke.sent&&revoke.sent<=revoke.received&&
    revoke.received<=cleared&&cleared-window.sent<15000&&cleared-window.beforeClick<15000);
}
