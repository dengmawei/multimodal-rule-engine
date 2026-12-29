// 纯判定边界测试，不加载浏览器或服务，不生成联验证据。
import test from 'node:test';
import assert from 'node:assert/strict';
import {diagnose,verifyClearance} from './timing.mjs';

const dispatch={run:'r',sent:1000};
const origin={stage:'s',partition:'p0',epoch:'1'};
const channel={...dispatch,started:2000,observed:22000,received:22500,origins:[origin]};
const hold={start:15000,end:16501,heldMillis:1500};
function audit(mode,change={}) {
  const target=mode==='target';
  const p={index:1,run:'r',node:target?'out0':'stats',stage:'s',partition:'p0',owner:'1',
    sent:15200,received:15999,startMillis:2000,observedAtMillis:15400,displayed:true,status:200,
    lag:{items:1,oldestMillis:1},signals:[target?'DELIVERY_LAG':'COMPUTE_LAG'],...change};
  return diagnose({mode,id:'r',probes:[p]},dispatch,channel,target?hold:null);
}

for(const mode of ['target','compute']) {
  test(mode+' 完整响应到达 POST+15s 边界只能诊断',()=>{
    assert.deepEqual(audit(mode).qualified,[1]);
    const late=audit(mode,{received:16000});
    assert.deepEqual(late.qualified,[]);
    assert.deepEqual(late.diagnosticOnly,[1]);
    assert.ok(late.gaps.length);
    assert.deepEqual(audit(mode,{displayed:false}).qualified,[]);
  });

  test(mode+' 不是同一在途读数、无正积压或信号时不得有证据',()=>{
    for(const bad of [{sent:1999},{received:22000},{observedAtMillis:15199},{observedAtMillis:16000},
      {run:'other'},{startMillis:1999},{stage:'other'},{partition:'p1'},{owner:'2'},{node:'other'},
      {status:404},{lag:null},{lag:{items:0,oldestMillis:1}},{lag:{items:1,oldestMillis:0}},
      {signals:[mode==='compute'?'DELIVERY_LAG':'COMPUTE_LAG']}]) {
      assert.deepEqual(audit(mode,bad).inFlight,[],JSON.stringify(bad));
    }
  });
}

test('不接受跨挂起边界、错轮或单靠挂起记录',()=>{
  assert.deepEqual(audit('target',{sent:14999}).inFlight,[]);
  assert.deepEqual(audit('target',{received:16502}).inFlight,[]);
  const report={mode:'target',id:'r',probes:[]};
  assert.throws(()=>diagnose(report,dispatch,{...channel,sent:999},hold));
  assert.throws(()=>diagnose(report,dispatch,channel,{...hold,heldMillis:1499}));
  assert.deepEqual(diagnose(report,dispatch,channel,hold).gaps,
    ['missed-held-window','target-backlog-and-age']);
});

test('Worker 晚于 POST 时限启动，即使读数落在真实 Worker 区间也不能通过',()=>{
  const probes=[{index:1,sent:20300,received:20600,observedAtMillis:20500,startMillis:20000,
    run:'r',node:'stats',stage:'s',partition:'p0',owner:'1',displayed:true,status:200,
    lag:{items:1,oldestMillis:1},signals:['COMPUTE_LAG']}];
  const r=diagnose({mode:'compute',id:'r',probes},dispatch,{...channel,started:20000},null);
  assert.equal(r.eligibleMillis,0);
  assert.deepEqual(r.diagnosticOnly,[1]);
  assert.deepEqual(r.qualified,[]);
  assert.deepEqual(r.gaps,['compute-queue-and-age']);
});

test('会话清理不得早于回执、错配命令、等自然到期或等重入查证',()=>{
  const window={beforeClick:100,sent:120};
  const receipt={requestId:'revoke',operation:'REVOKE',result:'INTERRUPTED',atDecision:{interrupted:true}};
  const revoke={run:'r',sent:300,received:363,result:'INTERRUPTED',receipt};
  verifyClearance(window,revoke,5000,'r');
  for(const at of [362,15100,15120,363+22326])assert.throws(()=>verifyClearance(window,revoke,at,'r'));
  assert.throws(()=>verifyClearance(window,revoke,5000,'other'));
  for(const wrong of [{requestId:'prepare'},{operation:'START'},{result:'START'},{atDecision:{interrupted:false}}])
    assert.throws(()=>verifyClearance(window,{...revoke,receipt:{...receipt,...wrong}},5000,'r'));
});
