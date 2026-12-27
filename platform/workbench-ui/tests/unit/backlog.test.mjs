import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {archiveFixture,stagedRun} from '../fixtures/backlog.mjs';
import {commitArchive,formatCount,peakIndex,stageCurve} from '../../src/run/backlog.js';
import {checkProjection} from '../../src/run/diagnostics.js';
import {projection} from '../run-fixture.mjs';

test('双端小时轮从逐秒位置选同刻峰值，截止独立读取摘要并与容量基线对账',()=>{
  const {history}=JSON.parse(readFileSync(new URL('../../../docs/capacity-baseline/baseline.json',import.meta.url)));
  const raw=archiveFixture();
  const {points,exact}=commitArchive('plant',raw);
  const peak=peakIndex(points);
  assert.equal(points.length,60);
  assert.equal(peak,26);
  assert.equal(raw.minutes[peak].timeUs,String(history.peak.timeUs));
  for (const point of points) assert.equal(point.before+point.after,point.count);
  assert.deepEqual([points[peak].count,points[peak].before,points[peak].after],
    [history.peak.gap,history.peak.beforeCommit,history.peak.afterCommit].map(BigInt));
  assert.deepEqual([exact.sourceGap,exact.before,exact.after,exact.sourceGap+exact.count],
    [history.exact.beforeSource,history.exact.beforeCommit,history.exact.afterCommit,history.exact.gap].map(BigInt));
  assert.notEqual(exact.b,BigInt(history.sampledDeadline.B));
});

test('协议、身份、分钟、累计关系不合法不能展示，两个目标不累加',()=>{
  for (const damage of [a=>a.spaceId='other',a=>a.protocol='MIXED',a=>a.minutes.pop(),
    a=>a.minutes[1].timeUs='1',a=>a.minutes[2].A='9999999999',a=>a.deadline.committed='0',
    a=>a.deadline.planned='0',a=>a.minutes[0].B=0]) {
    const raw=archiveFixture();
    damage(raw);
    assert.deepEqual(commitArchive('plant',raw),{invalid:true});
  }
});

test('旧版投影可读，目标分绑定，业务等待、平台延迟与未知分开，零值保留',()=>{
  assert.equal(stageCurve('plant',projection().items[0]),null);
  const data=projection();
  data.items[0]=stagedRun({slow:true});
  const curve=stageCurve('plant',checkProjection('plant',data).items[0]);
  const read=(index,i)=>curve.samples.at(index).values.get(curve.lanes[i].key);
  assert.deepEqual(read(-1,4),{count:0n,age:0n,wait:'无等待',receipts:{confirmed:5000n,pending:0n,unknown:0n}});
  assert.deepEqual(read(-1,5),{count:490n,age:1200n,wait:'外部等待',receipts:{confirmed:4510n,pending:489n,unknown:1n}});
  assert.equal(read(-1,2).wait,'业务等待');
  assert.equal(read(-1,6).wait,'平台延迟');
  assert.equal(formatCount(read(0,6).age),'未提供');
  assert.equal(formatCount(read(-1,4).count),'0');
  assert.equal(peakIndex([{count:null},{count:null}]),-1);
  assert.equal(peakIndex([{count:null},{count:0n},{count:0n}]),1);
  assert.equal(peakIndex([{count:9007199254740992n},{count:9007199254740993n}]),1);
});

test('分段数据隔离空间、运行、原版本及事件，拒绝假零、重复绑定、错时点、坏节点',()=>{
  const row=stagedRun();
  for (const k of Object.keys(row.stageCurve.context)) {
    const bad=structuredClone(row);
    bad.stageCurve.context[k]='other';
    assert.deepEqual(stageCurve('plant',bad),{invalid:true},k);
  }
  for (const damage of [s=>s.push(s[0]),s=>s[0].nodeId='other',s=>s[1].backlog='-1',
    s=>s[0].oldestWaitMillis='1',s=>s[1].backlog=0,s=>delete s[4].bindingVersion,s=>s[1].wait='bad',
    s=>s[4].receipts={confirmed:'0',pending:'1',unknown:'0'}]) {
    const bad=structuredClone(row);
    damage(bad.stageCurve.points[0].stages);
    assert.deepEqual(stageCurve('plant',bad),{invalid:true});
  }
  row.stageCurve.points.reverse();
  assert.deepEqual(stageCurve('plant',row),{invalid:true});
});
