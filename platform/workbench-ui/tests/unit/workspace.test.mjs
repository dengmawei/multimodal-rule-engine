import test from 'node:test';
import assert from 'node:assert/strict';
import {entries,readRoute,routeSearch} from '../../src/shell/routes.js';
import {subscribe} from '../../src/shell/workspace.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';

test('跨空间和草稿、正式运行混合定位不能静默降级成另一对象',()=>{
  const run={graph:'g',operation:'op',group:'G1',scope:'s',version:'V3',observedAt:'2026-12-20T01:00:00Z'};
  assert.throws(()=>routeSearch('plant','graph',run));
  assert.throws(()=>routeSearch('plant','debug',run));
  assert.throws(()=>routeSearch('plant','run',{...run,revision:'7'}));
  assert.throws(()=>routeSearch('plant','assets',{space:'peer',asset:'P061'}));
  assert.throws(()=>readRoute('?space=plant&view=run&operation=op&node=n'));
  assert.throws(()=>readRoute('?space=plant&view=assets&template=t&member=P061'));
});

test('导航只携带当前目标的可重建字段，修订保持十进制精度',()=>{
  assert.equal(entries.length,6);
  assert.equal(new Set(entries.map(item=>item.layout)).size,3);
  for(const {id} of entries)assert.deepEqual(readRoute(routeSearch('plant',id)),{space:'plant',view:id});
  const target={graph:'g:1',revision:'9007199254740993',node:'n.1'};
  assert.deepEqual(readRoute(routeSearch('plant','graph',{...target,credential:'private',operation:'old'})),
    {space:'plant',view:'graph',...target});
  for(const invalid of ['view=graph&space=a&node=x','view=graph&space=a&graph=g&revision=1.5',
    'view=graph&space=a&space=b','view=graph&space=a&graph=..','view=other&space=a','view=run&space=a&token=x'])
    assert.throws(()=>readRoute(invalid));
});

test('同名订阅先退订再切换，已排队的事件不能污染新空间',()=>{
  const views=[],a=new AbortController(),b=new AbortController();
  let late,closed=0;
  const detach=subscribe(a.signal,send=>{late=send;return ()=>closed++;},item=>views.push(item));
  late('A');a.abort();detach();
  subscribe(b.signal,send=>{send('B');return ()=>closed++;},item=>views.push(item));
  late('A');
  assert.deepEqual(views,['A','B']);
  assert.equal(closed,1);
  b.abort();
  assert.equal(closed,2);
});

test('代理根路径只限同源，已丢弃的读取即使网络忽略取消也不能返回数据或让新空间退出',async()=>{
  const common={origin:'https://example.test',bearer:'T'.repeat(40)};
  for(const base of ['https://other.test/','//other/','/../','/a?redirect=1/'])
    assert.throws(()=>new WorkbenchApi({...common,base}));
  const scope=new AbortController(),one=Promise.withResolvers(),two=Promise.withResolvers();
  let denied=0,calls=0;
  const api=new WorkbenchApi({...common,base:'/platform/workbench/',scope:scope.signal,onDenied:()=>denied++,
    fetch:async(url,request)=>{
      assert.ok(url.startsWith(common.origin+'/platform/workbench/api/'));
      if(url.endsWith('/close'))return Response.json({closed:true});
      return ++calls===1?one.promise:two.promise;
    }});
  const a=api.catalog('left'),b=api.access('left');
  scope.abort();
  one.resolve(Response.json({items:[],nextAfter:null}));
  two.resolve(Response.json({code:'FORBIDDEN'},{status:403}));
  await assert.rejects(a,/SESSION_ENDED/);
  await assert.rejects(b,/FORBIDDEN/);
  await assert.rejects(api.call('/api/write','POST'),/SESSION_ENDED/);
  assert.equal(denied,0);
  assert.deepEqual(await api.call('/api/workbench/spaces/left/preview-sessions/s/close','POST'),{closed:true});
});
