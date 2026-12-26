import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {batch,transfer,subscriptions,diagnosis,confirm} from '../acceptance/proxy-review/compare.mjs';

// 历史材料只用于校验核对逻辑，不能写入本轮代理索引。
const read=name=>JSON.parse(readFileSync(new URL('../../../docs/'+name+'.json',import.meta.url)));
const verify=rows=>Object.entries(rows).forEach(([path,pair])=>confirm(path,pair));

test('补绑逐点核对，不能仅凭两边都是 198 项放行',()=>{
  const keys=['scope','groups','draft','batch'];
  const data=Object.fromEntries(keys.map(key=>[key,read('pressure-drafts/'+key)]));
  data.pressure=read('graph-explanation/proxy/pressure');
  data.directory={points:data.scope.members.flatMap(m=>['inlet','outlet'].map(c=>
    ['D'+m.id.slice(1),c,'D'+m.id.slice(1)+'.'+c]))};
  verify(batch(data));
  data.directory.points[0]=data.directory.points[2];
  assert.throws(()=>verify(batch(data)),/F1/);
  data.batch.receipts[0].sourceRevision='other';
  assert.throws(()=>batch(data));
});

test('切换原请求只能有一个决定，旧目标必须按同一尝试结清',()=>{
  const results=read('point-transfer/results');
  const data={results,directory:{origin:{sourceInstanceId:results.first.sources[0].sourceInstance}},
    initial:read('point-transfer/transfer-initial'),change:read('point-transfer/transfer-switch'),
    reverse:read('point-transfer/transfer-reverse'),receivers:read('point-transfer/receivers')};
  // 历史轮次还没有提前回退的查证与分区投影，仅在单测内补充这两个测试条件。
  data.results.silent.transfer.partitions=[{stateOnly:true}];
  data.results.blockedRollback={reason:'PREVIOUS_TARGET_UNSETTLED'};
  verify(transfer(data));
  const id=data.change.commands[0].receipt.requestId;
  results.commands.push(results.commands.find(c=>c.intent.requestId===id));
  assert.throws(()=>transfer(data));
  results.commands.pop();
  data.receivers.A.writes[0].attemptId='other';
  assert.throws(()=>transfer(data));
});

test('双 Worker 接管后同值的另一个点更新不能冒充原事件',()=>{
  const browser=read('point-dependencies/automatic/12/browser');
  const round={facts:read('point-dependencies/automatic/12/workers')};
  verify(subscriptions({browser,round}));
  browser.assets.detail.activity.eventId='other';
  assert.throws(()=>subscriptions({browser,round}));
});

test('诊断查证和首页返回必须共享事件、帧及原尝试',()=>{
  const browser=read('run-joint/browser'),journal=read('run-joint/journal');
  const directory={stream:{ref:{spaceId:browser.homeReturn.target.space}},
    origin:{sourceInstanceId:journal.progress.delivery.result.trigger.sourceInstance.value}};
  const check=()=>verify(diagnosis({browser,journal,directory}));
  check();
  for(const [object,key] of [[browser.receiptReturn.link,'event'],[browser.homeReturn.target,'scope'],
    [journal,'attemptId'],[journal.head.frameDigest,'value'],[journal.progress.receiptId,'value']]){
    const saved=object[key];
    object[key]='other';
    assert.throws(check);
    object[key]=saved;
  }
  journal.target.applied.push(journal.effectId);
  assert.throws(check);
});
