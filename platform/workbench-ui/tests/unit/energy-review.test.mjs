import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {pumpReview,selectMeters,shiftReview} from '../../src/graph/energy/energy-sample.js';
import {periodPreview,coverageError} from '../../src/graph/energy/energy-period.js';
import {readResource} from '../../src/assets/metering-resources.js';

function fixture(name){
  const data=JSON.parse(readFileSync(new URL('../../../contract-json/src/test/resources/metering-calendar/v1/'+name+'.json',import.meta.url)));
  return readResource(data,data.ref);
}

test('逐笔对照原始区间和独立泵样本，空值不转换为零',()=>{
  const csv=path=>readFileSync(new URL('../../../'+path,import.meta.url),'utf8')
    .trim().split(/\r?\n/).slice(1).map(line=>line.split(','));
  const raw=csv('operator-examples/measurement-change/verify/raw-intervals.csv');
  assert.deepEqual(pumpReview(15).segments.map(s=>[s.start*60000,s.end*60000,s.meter]),
    raw.map(row=>[Number(row[1]),Number(row[2]),Number(row[4])]));
  for(const name of ['normal','missing','replacement','late']){
    const rows=csv('docs/pump-samples/v2/shifts-'+name+'.csv');
    const value=row=>row[10]===''?null:Number(row[10]);
    const values=metric=>rows.filter(r=>r[4]===metric).map(value);
    const r=shiftReview(name,5);
    assert.deepEqual(r.source.map(s=>[s.accepted*60,s.start*60,s.end*60,s.amount]),
      rows.filter(row=>row[4]==='delta').map(row=>[Number(row[2]),Number(row[7]),Number(row[8]),value(row)]));
    assert.deepEqual(r.rows.map(s=>s.confirmed),values('shift-confirmed'));
    assert.deepEqual(r.rows.map(s=>s.complete),values('shift-full'));
    assert.deepEqual(r.details.map(s=>s.amount).filter(q=>q!==null),values('difference'));
    assert.deepEqual([r.dayConfirmed,r.dayComplete],values('day-confirmed').concat(values('day-full')));
  }
});

test('一笔跨班区间共用引用，日报独立覆盖全天',()=>{
  for(const wait of [5,15]){
    const r=shiftReview('missing',wait);
    assert.deepEqual(r.rows.map(row=>[row.confirmed,row.assigned,row.complete]),
      [[80,470,null],[100,470,null],[60,480,60]]);
    assert.deepEqual(r.details.map(d=>[d.reason,d.amount,d.affected]),[['未分配',20,['一班','二班']]]);
    assert.deepEqual(r.rows.slice(0,2).map(row=>[row.gap.id,row.gap.minutes]),
      [[r.details[0].id,10],[r.details[0].id,10]]);
    assert.deepEqual([r.confirmed,r.dayComplete,r.dayMinutes,r.reconciled],[240,260,1440,true]);
  }
});

test('换表缺终值保留空量与未知时长，不能用新表读数补零',()=>{
  const r=shiftReview('replacement',5);
  assert.deepEqual([r.confirmed,r.dayConfirmed,r.dayComplete,r.dayMinutes,r.reconciled],[240,240,null,1420,false]);
  assert.deepEqual(r.details.map(d=>[d.left,d.right,d.amount,d.reason]),[[1000,20,null,'终值未知']]);
  assert.equal(selectMeters(['M01'],'replacement').total,null);
});

test('08:06 接管只在开放周期采用，另算截止不改原定稿，截止前在途仍接纳',()=>{
  const r=shiftReview('late',5);
  const original=structuredClone(r);
  assert.deepEqual(r.rows.map(s=>s.confirmed),[80,114,60]);
  assert.deepEqual(r.details.map(d=>[d.reason,d.amount,d.affected]),[['截止后确认',6,['一班']]]);
  assert.deepEqual([r.confirmed,r.dayComplete,r.reconciled],[254,260,true]);
  for(const [name,wait] of [['late',15],['normal',5],['inFlight',5]]){
    const full=shiftReview(name,wait);
    assert.deepEqual(full.rows.map(s=>s.complete),[86,114,60]);
    assert.deepEqual(full.details,[]);
    assert.equal(full.confirmed,260);
  }
  assert.deepEqual(r,original);
});

test('选择计量范围先校验包含关系，510 不出账',()=>{
  const invalid=selectMeters(['M12','M11','M01'],'normal');
  assert.match(invalid.blocked,/260 \+ 160 \+ 90 = 510/);
  assert.equal(invalid.total,undefined);
  assert.equal(selectMeters(['M11','M12'],'normal').total,250);
  assert.ok(selectMeters([],'normal').blocked);
});

test('半小时按实际有效时长积分，到期不补齐，双路仅完整时比较',()=>{
  const full=pumpReview(15),partial=pumpReview(10);
  assert.deepEqual(full.segments.map(s=>s.integral),[5,15,7.5]);
  assert.deepEqual([full.minutes,full.meter,full.complete,full.difference],[30,27.5,27.5,0]);
  assert.deepEqual([partial.minutes,partial.confirmed,partial.meter,partial.complete,partial.difference],[25,25,27.5,null,null]);
});

test('原版夜班跨午夜，调班、检修、未排班与生产日分别定位',()=>{
  const a=fixture('calendar-v3'),b=fixture('calendar-v4');
  const first=periodPreview(a,'2026-01-17','SHIFT');
  assert.equal(first[0].maintenance.length,1);
  assert.deepEqual(first.map(p=>p.minutes),[720,720]);
  assert.equal(first[1].range,'2026-01-17 20:00 – 2026-01-18 08:00');
  assert.deepEqual(periodPreview(b,'2026-01-18','SHIFT').map(p=>p.minutes),[780,660]);
  assert.equal(periodPreview(b,'2026-01-19','SHIFT')[1].unscheduled,true);
  assert.equal(periodPreview(a,'2026-01-18','PRODUCTION_DAY')[0].range,'2026-01-18 08:00 – 2026-01-19 08:00');
  assert.equal(periodPreview(a,'2026-01-18','NATURAL_DAY')[0].range,'2026-01-18 00:00 – 2026-01-19 00:00');
});

test('日历、有效期、方向、单位、目标对象和包含关系分别阻断',()=>{
  const calendar=fixture('calendar-v3'),scope=fixture('scope');
  const periods=periodPreview(calendar,'2026-01-18','SHIFT');
  const check=(ids,objects=['A','B'])=>coverageError(scope,ids,objects,periods);
  assert.equal(check(['M11','M12']),'');
  assert.match(check(['M11']),/目标/);
  assert.match(check(['M01','M11']),/总表/);
  assert.match(check(['M11','M15']),/方向/);
  assert.match(check(['M11','M16']),/单位/);
  assert.match(check(['M16'],['C']),/kWh/);
  assert.match(check(['M12','M14']),/重叠/);
  assert.match(coverageError(scope,['M01'],['A','B','C'],periodPreview(calendar,'2026-01-17','NATURAL_DAY')),/日历/);
  scope.endMillis=String(periods[1].end-1);
  assert.match(check(['M11','M12']),/有效期/);
});
