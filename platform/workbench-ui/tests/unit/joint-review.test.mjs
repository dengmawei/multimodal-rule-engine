import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {batch,transfer,subscriptions,diagnosis,confirm} from '../acceptance/proxy-review/compare.mjs';
import {trace} from '../acceptance/proxy-review/proxy-paths.mjs';

// 历史材料只用于校验核对逻辑，不能写入本轮代理索引。
const read=name=>JSON.parse(readFileSync(new URL('../../../docs/'+name+'.json',import.meta.url)));
const verify=rows=>Object.entries(rows).forEach(([path,pair])=>confirm(path,pair));

test('代理拒绝和恢复不能借用其他运行、空间或仅网关成功的记录',()=>{
  const row={id:'local/F5',objects:{run:'original'},versions:{}};
  const lines=[200,404,400,403,200].map(status=>
    '1 GET /api/control/spaces/a/runs/original/deliveries '+status+' '+status);
  const check=log=>trace(row,'a',log);
  assert.deepEqual(check(lines),[1,2,3,4,5]);
  for(const wrong of ['other','original/extra']) {
    assert.throws(()=>check(lines.with(3,lines[3].replace('original',wrong))),/F5/);
  }
  assert.throws(()=>check(lines.with(3,lines[3].replace('/a/','/b/'))),/F5/);
  assert.throws(()=>check(lines.with(4,lines[4].replace('200 200','200 502'))),/F5/);
  assert.throws(()=>check(lines.toReversed()),/F5/);
});

test('激活响应丢失后查原请求，不能取代为另一条命令的查询',()=>{
  const row={id:'hybrid/F3',objects:{run:'r',command:'activate'},versions:{}};
  const base='/api/control/spaces/a/runs/r/commands';
  const lines=['denied','activate','activate'].map(cmd=>'1 GET '+base+'/'+cmd+' 200 200');
  lines.push('2 POST '+base+' 200 200');
  const check=log=>trace(row,'a',log,{deniedCommand:'denied'});
  assert.deepEqual(check(lines),[1,2,3,4]);
  assert.throws(()=>check(lines.with(1,lines[1].replace('activate','other'))),/F3/);
});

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
    [browser.receiptReturn.link,'node'],[browser.homeReturn,'query'],[browser.receiptReturn,'range'],
    [browser.homeReturn.target,'observedAt'],[browser.receiptReturn.link,'observedAt'],
    [journal,'attemptId'],[journal.head.frameDigest,'value'],[journal.progress.receiptId,'value']]){
    const saved=object[key];
    object[key]='other';
    assert.throws(check);
    object[key]=saved;
  }
  journal.target.applied.push(journal.effectId);
  assert.throws(check);
});
