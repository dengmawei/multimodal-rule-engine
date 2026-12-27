import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {boundary,calendarDiff,crossings,duration,interval,timeline,wall} from '../../src/assets/production-calendar.js';
import {checkScope,checkTotal} from '../../src/assets/metering-scope.js';
import {calendarReference,checkIndex,meteringResources,readResource,sameBody} from '../../src/assets/metering-resources.js';

const vector=name=>JSON.parse(readFileSync(new URL('../../../contract-json/src/test/resources/metering-calendar/v1/'+name+'.json',import.meta.url),'utf8'));
const before=vector('calendar-v3'),after=vector('calendar-v4'),scope=vector('scope');
const old=vector('inherited'),specified=vector('specified');
const expectError=(run,{code,pointer})=>assert.throws(run,{code,pointer});

test('按开班日期与实际边界展示 12/12、13/11、跨夜、检修及未排班',()=>{
  assert.deepEqual(readResource(before,old.ref).days[1].shifts.map(duration),[12,12]);
  assert.deepEqual(readResource(after,specified.ref).days[1].shifts.map(duration),[13,11]);
  assert.equal(interval(after.days[1].shifts[1],'2026-01-18',after.zoneId),'21:00 – 次日 08:00');
  assert.equal(wall(before.days.at(-1).shifts.at(-1).endMillis,before.zoneId),'2026-01-20T08:00');
  const first=timeline(before.days[0],before);
  assert.equal(first.marks[0].left,'12.5%');
  assert.ok(Math.abs(parseFloat(first.midnight)-100*16/24)<1e-8);
  assert.equal(timeline(after.days[2],after).shifts[1].kind,'UNSCHEDULED');
  assert.deepEqual(calendarDiff(before,after).dates.map(d=>d.date),['2026-01-18','2026-01-19']);
});

test('交接前一毫秒查原版，交接时刻查候选，每个开放视图独立核对',()=>{
  const at=hour=>crossings(before,after,Number(boundary('2026-01-18T'+hour+':00',before.zoneId)));
  assert.deepEqual(at('08').map(x=>x.view),['NATURAL_DAY','NATURAL_DAY']);
  assert.equal(at('19').length,6);
  assert.deepEqual(at('20').filter(x=>x.view==='SHIFT').map(x=>x.side),['候选']);
  assert.equal(crossings(before,after,1768867200000).filter(x=>x.period==='无覆盖').length,2);
});

for(const row of vector('calendar-errors'))test('日历拒绝 '+row.code,()=>{
  const data=structuredClone(after);
  const path=row.path.slice(1).split('/'),field=path.pop();
  path.reduce((obj,key)=>obj[key],data)[field]=row.value;
  expectError(()=>readResource(data,specified.ref),row);
});

test('纽约不存在的墙钟拒绝，回拨必须选偏移且可往返',()=>{
  for(const row of vector('time-zones')){
    const run=()=>boundary(row.wall,row.zoneId,row.offset);
    if(row.code)expectError(run,row);
    else {
      assert.equal(Number(run()),Date.parse(row.instant));
      assert.equal(wall(run(),row.zoneId),row.wall);
    }
  }
});

test('范围可加必须覆盖独立目标，间接包含不能规避，倍率保持精确文本',()=>{
  checkTotal(scope,['M01'],['A','B','C']);
  checkTotal(scope,['M11','M12'],['A','B']);
  const data=structuredClone(scope);
  data.points[1].includes=['M17'];
  data.points.push({...data.points[1],pointId:'M17',includes:[],multiplier:'0.000000000000000000123'});
  assert.throws(()=>checkTotal(data,['M01','M17'],['A','B','C']),{code:'INCLUDED_METER'});
  data.points.at(-1).includes=['M11'];
  assert.throws(()=>checkScope(data),{code:'METER_INCLUSION_CYCLE'});
  data.points.at(-1).multiplier='0.0';
  assert.throws(()=>checkScope(data),{code:'INVALID_MULTIPLIER'});
});
for(const row of vector('scope-errors'))test('计量拒绝 '+row.code+row.pointer,()=>{
  expectError(()=>checkTotal(scope,row.selected,row.target),row);
});

test('显式来源只传工作台四字段，精确回读拒绝跨空间、缺版与附加授权',async()=>{
  const requests=[];
  const api=meteringResources({space:'plant',base:'/assets',client:{call:(...args)=>requests.push(args)}},{kind:'ASSET',id:'A'});
  api.setDefault('9',old.ref);
  assert.deepEqual(requests[0][2],{expectedRevision:'9',calendar:{
    spaceId:'plant',resourceId:'line',publishedVersion:'3',origin:'ASSET_INHERITED'}});
  assert.deepEqual(calendarReference(specified.ref,specified.source),{
    spaceId:'plant',resourceId:'line',publishedVersion:'4',origin:'RULE_SPECIFIED'});
  assert.throws(()=>readResource(null,old.ref),{code:'CALENDAR_VERSION_MISSING'});
  assert.throws(()=>api.publish('日历',{...after,writable:true}));
  assert.throws(()=>checkIndex({spaceId:'other',target:{},directoryRevision:'1',resources:[],
    canPublish:true,canSetDefault:true,calendar:null,sourceLabel:null,localDefault:null},'plant',{}),{code:'SPACE_MISMATCH'});
  assert.equal(requests.length,1);
});

test('回读允许集合换序，禁止正文漂移',()=>{
  const actual=structuredClone(scope);
  actual.points[0].objects.reverse();
  assert.equal(sameBody(actual,scope),true);
  actual.points[0].multiplier='100';
  assert.equal(sameBody(actual,scope),false);
  assert.equal(sameBody(before,after),false);
  const small=structuredClone(scope);
  small.points[0].multiplier='0.00000001230';
  actual.points[0].multiplier='1.230E-8';
  checkScope(actual);
  assert.equal(sameBody(actual,small),true);
  actual.points[0].multiplier='1.23E-8';
  assert.equal(sameBody(actual,small),false);
});
