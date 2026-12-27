// 只连接本轮 verify.py --serve。所有浏览器操作使用生产静态包和真实会话，不存储身份或 HAR。
import {chromium,expect} from '@playwright/test';
import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {join,dirname} from 'node:path';
import {once} from 'node:events';

const [origin,file,output]=process.argv.slice(2);
assert.match(origin,/^http:\/\/127\.0\.0\.1:\d+$/);
const json=path=>JSON.parse(readFileSync(path,'utf8'));
const {tokens,spaceId}=json(file);
const calendar=json(join(dirname(file),'calendar-v4.json')),scope=json(join(dirname(file),'scope.json'));
const original=json(new URL('../../../contract-json/src/test/resources/metering-calendar/v1/calendar-v3.json',import.meta.url));
original.ref.spaceId=spaceId;
const root='/api/control/spaces/'+spaceId+'/assets';
const base='/metering/ASSET/A',peer='/metering/GROUP/peer';
const path='PRODUCTION_CALENDAR/line/',meter='METERING_SCOPE/workshop/1';
const browser=await chromium.launch({channel:'chrome',headless:true,args:['--no-proxy-server']});
const report={chrome:browser.version(),checks:[],writes:[],readback:{},posts:0};
const check=(name,facts={})=>{
  console.log('PASS',name);
  report.checks.push({name,...facts});
};
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const dialog=page=>page.locator('dialog[open]');
const field=(page,p)=>dialog(page).locator('[data-path="'+p+'"]');
const choose=(page,key)=>page.getByLabel('已发布版本').selectOption(key);
const visible=(page,text)=>expect(dialog(page)).toContainText(text,{timeout:15000});
const capture=(page,name)=>dialog(page).screenshot({path:join(output,name+'.png')});
const time=value=>new Date(Number(value)).toISOString().slice(0,16);

async function login(role){
  const page=await browser.newPage({viewport:{width:1366,height:1240}});
  page.setDefaultTimeout(15000);
  page.on('request',req=>{
    if(req.method()!=='POST'||!req.url().startsWith(origin+root))return;
    const body=req.postDataJSON();
    report.posts++;
    report.writes.push({role,path:req.url().slice((origin+root).length),body});
  });
  await page.goto(origin+'/?space='+spaceId+'&view=assets&asset=A');
  await connect(page,role);
  return page;
}
async function connect(page,role){
  await page.locator('#credential').fill(tokens[role]);
  await button(page,'连接工作台').click();
  if(role==='denied')return;
  await button(page,'日历与计量关系').click();
}
async function reload(page,role='assets'){
  await page.reload();
  await connect(page,role);
}

// 仅通过同源 Nginx 做独立回读和并发写，禁止携带凭据跳转或重试。
async function api(role,where,body,status=200,code=null){
  if(body)report.posts++;
  const res=await fetch(origin+root+where,{method:body?'POST':'GET',redirect:'error',
    headers:{Authorization:'Bearer '+tokens[role],'Content-Type':'application/json'},
    body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(15000)});
  assert.equal(res.status,status,where);
  const result=await res.json();
  if(code)assert.deepEqual(result,{code});
  return result;
}
const read=(where=base)=>api('assets',where);
async function verifyDefault(label,version,local,revision){
  const data=await read();
  assert.equal(data.sourceLabel,label);
  assert.equal(data.calendar.publishedVersion,version);
  assert.equal(data.directoryRevision,revision);
  assert.deepEqual(data.localDefault,local);
  check('readback '+label+' V'+version,{revision,calendar:data.calendar,localDefault:data.localDefault});
}
const next=r=>String(BigInt(r)+1n);

// 真实写入成功后只丢弃回执。浏览器必须停在待核实，查证只能 GET，最后再核对网关 POST 数。
async function loseReceipt(page,action,confirm,verify,done){
  const url=origin+root+base+'/'+action;
  const start=report.posts;
  let sent;
  await page.route(url,async route=>{
    const reply=await route.fetch({maxRetries:0,maxRedirects:0});
    sent=reply.status();
    await route.abort('failed');
  },{times:1});
  await button(page,confirm).click();
  await visible(page,'结果待核实');
  assert.equal(sent,200);
  await expect(button(page,verify)).toBeVisible();
  if(action==='default'&&report.writes.at(-1).body.calendar)await capture(page,'pending');
  await button(page,verify).click();
  await visible(page,done);
  assert.equal(report.posts,start+1);
  check('discarded '+action+' receipt',{upstream:sent,postCount:1});
}

async function editCalendar(page){
  await button(page,'编辑新版').click();
  const pick=page.getByLabel('定位日期');
  await pick.selectOption('1');
  await page.getByLabel('整日替换').check();
  const start=field(page,'/days/1/shifts/1/startMillis');
  await start.fill('2026-01-18T22:00');
  await visible(page,'缺班');
  await expect(button(page,'发布新版')).toBeDisabled();
  await dialog(page).getByRole('alert').click();
  await expect(start).toBeFocused();
  await start.fill('2026-01-18T19:00');
  await visible(page,'重叠');
  await expect(button(page,'发布新版')).toBeDisabled();
  await start.fill('2026-01-18T21:00');
  await field(page,'/days/1/shifts/0/endMillis').fill('2026-01-18T21:00');
  await pick.selectOption('2');
  await page.getByLabel('整日替换').check();
  await field(page,'/days/2/shifts/1/code').fill('off');
  await field(page,'/days/2/shifts/1/name').fill('未排班');
  await field(page,'/days/2/shifts/1/kind').selectOption('UNSCHEDULED');
  await button(page,'发布新版').click();
  await button(page,'确认发布').click();
  await visible(page,'新版已发布并回读');
  assert.deepEqual(report.writes.at(-1).body.resource,calendar);
  report.readback.v4=await read(base+'/'+path+'4');
  report.readback.v3=await read(base+'/'+path+'3');
  assert.deepEqual(report.readback.v4,calendar);
  assert.deepEqual(report.readback.v3,original);
  for(const text of ['夜班 · 11 小时','白班 · 13 小时','次日 08:00','未排班 · 12 小时','2 个生产日变化','自然日 · 冲突'])
    await visible(page,text);
  await capture(page,'calendar');
  check('gap, overlap, 13/11, unchanged V3');
}

async function publishScope(page){
  await button(page,'新建计量范围').click();
  await field(page,'/ref/resourceId').fill('workshop');
  await field(page,'/name').fill('车间用电');
  for(const k of ['startMillis','endMillis'])await field(page,'/'+k).fill(time(scope[k]));
  for(const [i,p] of scope.points.entries()){
    if(i)await button(page,'添加计量点').click();
    const row=dialog(page).locator('.point.editing').nth(i);
    for(const k of ['pointId','unit','multiplier','objects','includes']){
      await field(page,'/points/'+i+'/'+k).fill(String(p[k]));
      await field(page,'/points/'+i+'/'+k).blur();
    }
    await row.getByLabel('方向').selectOption(p.direction);
    await row.getByLabel('穷尽覆盖').setChecked(p.exhaustive);
  }
  await button(page,'发布新版').click();
  await loseReceipt(page,'publish','确认发布','查证原版本 workshop V1','新版已发布并回读');
  assert.deepEqual(report.writes.at(-1).body.resource,scope);
  report.readback.scope=await read(base+'/'+meter);
  assert.deepEqual(report.readback.scope,scope);
  const tick=name=>dialog(page).getByRole('checkbox',{name,exact:true}).check();
  for(const name of ['A','B','M11','M12'])await tick(name);
  await visible(page,'范围可加');
  await tick('M01');
  await visible(page,'总表与所含分表不能相加');
  await capture(page,'scope');
  check('7 meters, M11+M12, M01 overlap');
}

async function run(){
  const page=await login('assets');
  await visible(page,'资产继承 · lineA');
  await visible(page,'夜班 · 12 小时');
  const first=(await read()).directoryRevision;
  await verifyDefault('lineA','3',null,first);
  await api('assets',base+'/'+path+'4',null,404,'CALENDAR_VERSION_MISSING');
  await editCalendar(page);
  const published=next(first);
  await verifyDefault('lineA','3',null,published);
  await api('assets',base+'/publish',{name:'不同名称',resource:calendar},409,'RESOURCE_VERSION_CONFLICT');

  await button(page,'保存为本级默认').click();
  await loseReceipt(page,'default','确认变更','查证原版本 line V4','默认日历变更已回读');
  const saved=next(published);
  await verifyDefault('设备A','4',calendar.ref,saved);
  await reload(page);
  await visible(page,'资产继承 · 设备A');
  await visible(page,'夜班 · 11 小时');
  await capture(page,'local-default');
  await choose(page,path+'3');
  await visible(page,'夜班 · 12 小时');
  await choose(page,path+'4');
  await button(page,'撤销本级默认').click();
  await loseReceipt(page,'default','确认变更','查证原版本 line V4','默认日历变更已回读');
  const restored=next(saved);
  await verifyDefault('lineA','3',null,restored);
  await reload(page);
  await visible(page,'资产继承 · lineA');
  await visible(page,'夜班 · 12 小时');
  await capture(page,'restored');
  await publishScope(page);
  await choose(page,path+'4');
  await button(page,'保存为本级默认').click();
  const ref={spaceId,resourceId:'line',publishedVersion:'4',origin:'ASSET_INHERITED'};
  assert.deepEqual(report.writes[1].body,{expectedRevision:published,calendar:ref});
  assert.deepEqual(report.writes[2].body,{expectedRevision:saved,calendar:null});
  const revision=(await read()).directoryRevision;
  assert.equal(revision,next(restored));
  await api('assets',peer+'/default',{expectedRevision:revision,calendar:ref});
  await button(page,'确认变更').click();
  await visible(page,'目录修订已变化');
  await button(page,'重读资源').click();
  await visible(page,'同层有多个日历来源');
  await capture(page,'conflict');
  await api('assets',peer+'/default',{expectedRevision:next(revision),calendar:null});
  await button(page,'重读资源').click();
  await visible(page,'夜班 · 12 小时');
  const stable=await read();
  assert.equal(stable.directoryRevision,next(next(revision)));
  check('stale revision, ambiguous peer, restoration',{revision:stable.directoryRevision});

  const viewer=await login('viewer');
  await visible(viewer,'夜班 · 12 小时');
  await expect(button(viewer,'编辑新版')).toHaveCount(0);
  await expect(button(viewer,'保存为本级默认')).toHaveCount(0);
  await api('viewer',base+'/publish',{name:'一线班表',resource:calendar},403,'ACCESS_DENIED');
  const change={expectedRevision:stable.directoryRevision,calendar:ref};
  await api('viewer',base+'/default',change,403,'ACCESS_DENIED');
  const denied=await login('denied');
  await expect(denied.getByText(/无权操作业务资产/)).toBeVisible();
  await denied.close();
  await api('denied',base,null,403,'ACCESS_DENIED');
  await api('assets',base+'/default',{...change,calendar:{...ref,spaceId:'other'}},403,'ACCESS_DENIED');
  assert.deepEqual(await read(),stable);
  check('viewer cannot write, unauthorized and cross-space requests denied');

  // 包服务重启会暂时失去登录入口。只在这段窗口暂缓发出轮询 GET，
  // 重启后仍由真实包服务响应。保留工作台超时、空间复核和写请求原样。
  await reload(page);
  await reload(viewer,'viewer');
  await choose(page,path+'4');
  await button(page,'保存为本级默认').click();
  await expect(button(page,'确认变更')).toBeVisible();
  const ready=Promise.withResolvers();
  const deferred=[];
  for(const session of [page,viewer]){
    await session.route(origin+'/api/t05/spaces/'+spaceId+'/operator-access',async route=>{
      assert.equal(route.request().method(),'GET');
      const start=Date.now();
      await ready.promise;
      deferred.push(Date.now()-start);
      await route.continue();
    },{times:1});
  }
  console.log('revoke');
  const [reply]=await once(process.stdin,'data');
  process.stdin.pause();
  assert.equal(String(reply).trim(),'REVOKED');
  ready.resolve();
  const rejected=page.waitForResponse(origin+root+base+'/default');
  await button(page,'确认变更').click();
  const response=await rejected;
  assert.equal(response.status(),403);
  assert.deepEqual(await response.json(),{code:'ACCESS_DENIED'});
  await expect(page.getByText(/无权操作业务资产/)).toBeVisible();
  await expect(dialog(page)).toHaveCount(0);
  await expect(page).not.toHaveURL(/asset=A/);
  await expect(page.getByText(/lineA/)).toHaveCount(0);
  await page.locator('.asset-panel').screenshot({path:join(output,'denied.png')});
  for(const suffix of ['', '/'+path+'3'])await api('assets',base+suffix,null,403,'ACCESS_DENIED');
  await api('assets',base+'/publish',{name:'一线班表',resource:calendar},403,'ACCESS_DENIED');
  assert.deepEqual(await api('viewer',base+'/'+path+'3'),original);
  const last=await api('viewer',base);
  assert.equal(last.directoryRevision,stable.directoryRevision);
  assert.equal(last.canPublish,false);
  assert.equal(last.canSetDefault,false);
  await reload(viewer,'viewer');
  await visible(viewer,'夜班 · 12 小时');
  check('revocation clears location, viewer reloads V3',{revision:last.directoryRevision,
    status:response.status(),accessDelayMillis:deferred});
  assert.equal(report.writes.length,6);
  const evidence=JSON.stringify(report,(key,value)=>key==='spaceId'?'isolated-space':value,2);
  assert.ok(Object.values(tokens).every(token=>!evidence.includes(token)));
  writeFileSync(join(output,'checks.json'),evidence+'\n');
}
try{await run();}
finally{await browser.close();}
