import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {message} from '../fixtures/window-sources.mjs';
import {readOriginal,readStages} from '../../src/run/stage-progress.js';

const recorded=()=>JSON.parse(readFileSync(new URL('../../../docs/stage-observation/stage-progress.json',import.meta.url)));
const api=(call,space='plant-a')=>({client:{call},space,base:'/runs'});
const read=page=>readStages(api(()=>page),'replay');

test('读取跨模块阶段原件，同分区投影差额变化与未知回执收敛，缺测不当零',async()=>{
  const {curves:[curve]}=await read(recorded());
  assert.equal(curve.samples.length,2);
  const [old,latest]=curve.samples;
  assert.equal(old.values.get('projection').count,1n);
  assert.equal(latest.values.get('projection').count,0n);
  assert.equal(old.values.get('source').count,null);
  assert.equal(old.values.get('backup').age,null);
  assert.equal(old.values.get('timers').count,0n);
  const b=curve.lanes.find(l=>l.title==='目标 B · 绑定 3').key;
  assert.deepEqual(old.values.get(b).receipts,{confirmed:0n,pending:0n,inFlight:1n,unknown:1n});
  assert.deepEqual(latest.values.get(b).receipts,{confirmed:1n,pending:0n,inFlight:0n,unknown:0n});
});

test('分段耗时保留未观测、零和正数，不能按提交数补填',async()=>{
  const page=recorded();
  Object.assign(page.items[0].progress.compute,{computeNanos:null,commitNanos:0});
  Object.assign(page.items[1].progress.compute,{computeNanos:48,commitNanos:null});
  const {curves:[curve]}=await read(page);
  assert.deepEqual(curve.samples.map(p=>[p.computeNanos,p.commitNanos]),[[null,0n],[48n,null]]);
});

test('拒收错误身份、负队列、超出权威头、交付计数不守恒、游标回退和精度丢失',async()=>{
  for (const change of [
    p=>p.compute.runId='other',p=>p.window.context.graph.spaceId='other',p=>p.backup.observation.query.sourceInstanceId='x',
    p=>p.targets.push(p.targets[0]),p=>p.targets[1].inFlight=0,p=>p.compute.queue={items:-1},
    p=>p.compute.committed=2**53,p=>p.projection.applied=43,p=>p.window.attempts[0].original.runId='wrong',
    p=>p.compute.unresolved=44,p=>p.timers.due=3,p=>p.compute.computeNanos=-1,p=>p.compute.commitNanos=2**53,
    p=>p.backup.observation.committedAt=p.backup.observation.observedAt+1
  ]) {
    const page=recorded();
    change(page.items[0].progress);
    await assert.rejects(()=>read(page));
  }
  await assert.rejects(()=>read({...recorded(),nextAfter:'0'}));
  await assert.rejects(()=>read({...recorded(),hasMore:true}));
});

test('跨页序号不转数字，保留截断提示，按持有代次分组并按采样时刻排序',async()=>{
  const first=9007199254741000n;
  const calls=[];
  const {curves,truncated}=await readStages(api((path,method)=>{
    assert.equal(method,'GET');
    const offset=calls.length*16;
    calls.push(path);
    const items=Array.from({length:offset?1:16},(_,i)=>{
      const entry=recorded().items[0];
      entry.sequence=String(first+BigInt(offset+i));
      entry.progress.window.context.observedAtMillis+=20-offset-i;
      if (offset) entry.progress.compute.ownerEpoch='10';
      return entry;
    });
    return {items,nextAfter:items.at(-1).sequence,hasMore:!offset,truncated:!offset};
  }),'replay');
  assert.ok(truncated);
  assert.equal(curves.length,2);
  assert.equal(curves[0].samples[0].entry.sequence,String(first+15n));
  assert.deepEqual(calls,['/runs/replay/progress?after=0&limit=16','/runs/replay/progress?after=9007199254741015&limit=16']);
});

test('原窗精确到分支和时刻，查证不能替换原回执，明确未提交不能被误读为已提交',async()=>{
  const data=message('diagnostic').data;
  const {context,branch,cutoffMillis,trustedThroughMillis,computation,targets}=data;
  const w={context,branch,cutoffMillis,trustedThroughMillis,computation,state:data.result.state,attempts:targets};
  const client=api((path,method)=>{
    assert.equal(path,'/runs/run-1/events/t5/windows/0/COMPLETE/at/13000');
    assert.equal(method,'GET');
    return message('diagnostic');
  },'demo');
  assert.equal((await readOriginal(client,w)).result.value,28);
  await assert.rejects(()=>readOriginal(client,{...w,attempts:[targets[0],message('attempt-confirmed').data]}));
  await assert.rejects(()=>readOriginal(client,{...w,trustedThroughMillis:12000}));
  const pending={...w,computation:'NOT_COMMITTED',attempts:[]};
  await assert.rejects(()=>readOriginal(client,pending));
  const original=message('diagnostic');
  Object.assign(original.data,{computation:'NOT_COMMITTED',targets:[]});
  assert.equal((await readOriginal(api(()=>original,'demo'),pending)).computation,'NOT_COMMITTED');
});
