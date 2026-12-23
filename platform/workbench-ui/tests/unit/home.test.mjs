import test from 'node:test';
import assert from 'node:assert/strict';
import {readRoute,routeSearch} from '../../src/shell/routes.js';
import {checkRunTarget,matchRun,runTarget,targetNotice} from '../../src/home/run-target.js';
import {useVisits} from '../../src/home/visits.js';
import {emptyFilters,filterRuns,focusCounts,runAssessment,summarizeRuns} from '../../src/home/run-summary.js';
import {runVisits,resolveVisit} from '../../src/home/run-visits.js';
import {projection} from '../run-fixture.mjs';

test('每条运行只汇总已指定且能核对的首因，过期或证据矛盾不计入异常',()=>{
  const {items}=projection();
  const [missing,pending,unknown,failed]=items;
  const summary=summarizeRuns(items,true,10);
  assert.deepEqual(summary.counts,{all:4,issue:4,unknown:0});
  assert.equal(summary.rows[0].row,unknown);
  assert.deepEqual(summarizeRuns(items,false,10).counts,{all:4,issue:0,unknown:4});
  for (const item of [
    {...missing,eventExpired:true},{...missing,reason:' '},{...missing,nodeId:null},
    {...missing,members:[]},{...missing,calculation:'NORMAL'},
    {...failed,nodeId:'input'},{...failed,calculation:'WAITING'},
    {...pending,delivery:'UNKNOWN'},{...pending,deliveries:[],deliveryBacklog:'101'},
    {...unknown,nodeId:'input'},{...unknown,deliveries:[unknown.deliveries[1]]},
    {...unknown,deliveries:[{...unknown.deliveries[0],attemptId:null}]},
    {...unknown,cause:'constructor'}
  ]) {
    const result=summarizeRuns([item],true,1);
    assert.equal(result.rows[0].priority,false);
    assert.deepEqual(result.counts,{all:1,issue:0,unknown:1});
  }
  assert.equal(runAssessment({...missing,cause:'NONE'},true).kind,'none');
});

test('同一观测的帧、阶段队列、恢复边界和目标必须与声明的首因相符',()=>{
  const row=projection().items[2];
  for (const [cause,field] of [['BACKPRESSURE','queues'],['UNCONFIRMED','frames'],['GAP','recovery']]) {
    assert.equal(runAssessment({...row,cause},true).kind,'issue');
    assert.equal(runAssessment({...row,cause,[field]:[]},true).kind,'unknown');
  }
  for (const cause of ['REJECTED','CONFLICT']) {
    const delivery={...row.deliveries[0],state:cause};
    assert.equal(runAssessment({...row,cause,delivery:cause,deliveries:[delivery]},true).kind,'issue');
    assert.equal(runAssessment({...row,cause,delivery:cause},true).kind,'unknown');
  }
});

const row={operationId:'op-1',groupId:'G1',graphId:'temperature',version:'V3',runScope:'run-1',
  observedAt:'2026-12-20T12:00:00.000Z',eventId:'wait-1',nodeId:'associate',nodes:[{nodeId:'associate'}]};
test('首页运行定位保留原观测，不按同名机组匹配新版，旧事件或节点失效时不推断恢复',()=>{
  const target=runTarget(row);
  const link=routeSearch('plant','run',target);
  assert.deepEqual(readRoute(link),{...target,view:'run',space:'plant'});
  for(const key of ['operationId','groupId','graphId','version','runScope'])
    assert.equal(matchRun({...row,[key]:'another'},target),false);
  for(const key of ['operation','group','graph','version','scope','observedAt'])
    assert.throws(()=>checkRunTarget({...target,[key]:undefined}));
  assert.throws(()=>readRoute(link+'&event=old'));
  assert.throws(()=>checkRunTarget({...target,observedAt:'unknown'}));
  assert.equal(targetNotice(row,target),'');
  assert.match(targetNotice({...row,observedAt:'2026-12-20T11:59:00Z'},target),/未知/);
  assert.match(targetNotice({...row,eventId:'wait-2'},target),/事件已失效/);
  assert.match(targetNotice({...row,eventExpired:true},target),/事件已失效/);
  assert.match(targetNotice({...row,nodes:[]},target),/节点已失效/);
});

test('访问记录只保留引用，收藏锁定修订与节点，结束会话后的异步结果不写入',()=>{
  const storage=new Map(),controller=new AbortController();
  globalThis.localStorage={getItem:key=>storage.get(key),setItem:(key,value)=>storage.set(key,value)};
  try{
    const open=()=>useVisits({client:{base:'/a'},space:'plant',access:{actorId:'user'},signal:controller.signal});
    const history=open(),first={graph:'g',revision:'0',node:'n'};
    history.visit({...first,title:'private',configJson:'private'});
    history.toggle(first);
    for(let i=1;i<9;i++)history.visit({graph:'g'+i,revision:String(i)});
    assert.equal(open().recent.value.length,5);
    assert.deepEqual(open().pins.value,[first]);
    assert.doesNotMatch([...storage.values()].join(''),/private/);
    controller.abort();
    history.visit(first);
    assert.equal(open().recent.value[0].graph,'g8');
  }finally{delete globalThis.localStorage;}
});

test('首页按运行身份去重，缺员与未确认分计，正常等待、过期、缺证不生成异常',()=>{
  const [missing,pending,unknown,failed]=projection().items;
  const rows=[missing,{...missing,groupId:'G5'},unknown,{...pending,cause:'NONE',reason:'等待下一周期'},
    {...failed,eventExpired:true},{...unknown,operationId:'other',deliveries:[]}];
  const summary=summarizeRuns(rows,true,0);
  assert.deepEqual(summary.counts,{all:6,issue:3,unknown:2});
  assert.deepEqual(focusCounts(summary.rows),{running:4,missing:2,receipt:1});
  const select=range=>filterRuns(summary.rows,{...emptyFilters(),range},'','').map(entry=>entry.row.groupId);
  assert.deepEqual(select('missing'),['G1','G5']);
  assert.deepEqual(select('receipt'),['G3']);
  assert.deepEqual(select('running'),['G1','G5','G3','G2','G3']);
  const stale=summarizeRuns(rows,false,0);
  assert.equal(filterRuns(stale.rows,{...emptyFilters(),instance:'RUNNING'},'','').length,0);
});

test('组合筛选在同一行核对实例、目标、成员与观测时间，结束分钟包含在内',()=>{
  const {items}=projection();
  const local=new Date(2026,11,20,12,0,59,999);
  items[2].observedAt=local.toISOString();
  const {rows}=summarizeRuns(items,true,0);
  const match=options=>filterRuns(rows,{range:'issue',target:'A',instance:'RUNNING',
    from:'2026-12-20T12:00',until:'2026-12-20T12:00',...options},'p102','UNKNOWN');
  assert.equal(match({})[0].row,items[2]);
  for (const options of [{from:'2026-12-20T12:01'},{until:'2026-12-20T11:59'},
    {instance:'PAUSED'},{range:'unknown'},{target:'a'},{target:'B'}]) assert.equal(match(options).length,0);
});

test('运行收藏限当前监控会话，事件失效、撤权、换版和缺失节点均不可重开',()=>{
  const monitor={},visits=runVisits(monitor),target=runTarget(row);
  visits.toggle(target);
  visits.remember(target);
  visits.remember({...target,observedAt:'2026-12-20T12:00:01Z'});
  assert.deepEqual(visits.recent,[target]);
  assert.equal(runVisits(monitor).pinned(target),true);
  assert.equal(runVisits({}).pinned(target),false);
  assert.equal(resolveVisit([row],target).row,row);
  for (const change of [{version:'V4'},{eventExpired:true},{eventId:'later'},{nodes:[]}]) {
    assert.equal(resolveVisit([{...row,...change}],target).row,null);
  }
  assert.equal(resolveVisit([],target).row,null);
  visits.clear();
  assert.deepEqual(visits.pins,[]);
  assert.deepEqual(visits.recent,[]);
});
