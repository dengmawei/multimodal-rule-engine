import assert from 'node:assert/strict';
import {existsSync,readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as wait} from 'node:timers/promises';
import {chromium,expect} from '@playwright/test';
import {diagnose,positiveLag,postBudget,verifyClearance} from './timing.mjs';

// 仅接受本轮管道中的临时身份和回环端口。凭据、原窗及捕获正文均不落盘。
const {mode,plan,space,bearer,port}=JSON.parse(readFileSync(0,'utf8'));
assert.ok(Number.isInteger(port)&&port>0&&port<65536);
const origin='http://127.0.0.1:'+port;
const file=name=>join(process.argv[2],name);
const read=name=>JSON.parse(readFileSync(file(name),'utf8'));
const mark=name=>writeFileSync(file(name),'',{flag:'wx'});
async function until(name,end=Date.now()+120000) {
  while(!existsSync(file(name))) {
    assert.ok(Date.now()<end,'missing '+name);
    await wait(30);
  }
}

const id=plan.operationId, target=mode==='target';
const runs='/api/control/spaces/'+space+'/runs',base=runs+'/'+id;
const progress=base+'/progress?after=0&limit=16',captures=base+'/captures';
const report={mode,id,version:plan.version,calls:[],errors:[],gaps:[],captures:[],points:[],probes:[]};
const browser=await chromium.launch({channel:'chrome',headless:true});
report.chrome=browser.version();
const page=await browser.newPage({viewport:{width:1440,height:1000}});
page.setDefaultTimeout(15000);
const sent=new WeakMap();
page.on('request',req=>sent.set(req,Date.now()));
page.on('pageerror',e=>report.errors.push(e.name));
page.on('response',async res=>{
  const url=new URL(res.url());
  if(!url.pathname.startsWith('/api/'))return;
  const method=res.request().method();
  report.calls.push([Date.now(),method,url.pathname+url.search,res.status()]);
  if(url.pathname===captures&&res.ok()) {
    const data=await res.json().catch(()=>null);
    if(data)report.captures.push({reason:data.reason,hasSample:data.sample!=null});
  }
});
const button=(scope,name)=>scope.getByRole('button',{name,exact:true});
const region=name=>page.getByRole('region',{name,exact:true});
const stages=region('运行阶段查询'),panel=region('分段积压诊断'),proof=region('原节点证据');
const row=page.locator('button.obs-row').filter({hasText:id});
const response=path=>page.waitForResponse(r=>r.request().method()==='GET'&&r.url()===origin+path);
const shot=(scope,name)=>scope.screenshot({path:file(name+'.png')});

function parent(snapshot) {
  assert.equal(snapshot.spaceId,space);
  assert.ok(snapshot.fresh);
  const matches=snapshot.items.filter(r=>r.operationId===id);
  assert.equal(matches.length,1);
  const r=matches[0];
  for(const key of ['graphId','graphRevision','version','planFingerprint'])assert.equal(r[key],plan[key]);
  assert.equal(r.runScope,id);
  return r;
}
async function query(probe=false) {
  await stages.getByLabel('分段观测运行 ID').fill(id);
  const [req]=await Promise.all([
    page.waitForRequest(r=>r.method()==='GET'&&r.url()===origin+progress),
    button(stages,'查询分段进度').click()
  ]);
  const res=await req.response();
  assert.ok(res&&res.request()===req);
  const data=await res.json();
  if(probe) {
    const timing={index:report.probes.length+1,sent:sent.get(req),received:Date.now(),status:res.status()};
    assert.ok(timing.sent<=timing.received);
    report.probes.push(timing);
  }
  if(res.status()===404) {
    assert.equal(data.code,'POINT_OBSERVATION_NOT_FOUND');
    await expect(stages).toContainText('未找到可见的运行或异常');
    await expect(panel).toHaveCount(0);
    return null;
  }
  assert.equal(res.status(),200);
  assert.equal(data.truncated,false);
  assert.equal(data.hasMore,false);
  return data;
}

// 仅按当前运行的原始条数和最老等待判断。慢回执、输入量、耗时、提交头都不能替代队列。
function latest(data) {
  if(!data?.items.length)return null;
  const node=target?'out0':'stats';
  const rows=data.items.filter(e=>e.progress.window.context.nodeId===node);
  if(!rows.length)return null;
  const entry=rows.sort((a,b)=>a.progress.window.context.observedAtMillis-
    b.progress.window.context.observedAtMillis).at(-1);
  const {progress:p,signals}=entry,{window:w,compute:c}=p,ctx=w.context;
  assert.deepEqual(ctx.graph,{spaceId:space,graphId:plan.graphId,graphRevision:plan.graphRevision});
  assert.deepEqual([ctx.runId,c.runId,c.spaceId,c.version],[id,id,space,plan.version]);
  assert.ok(plan.stages.some(s=>s.stageId===c.stageId));
  const binding=p.targets.find(t=>t.targetId==='A'&&t.bindingRevision==='7');
  const lag=target?binding?.backlog:c.queue;
  assert.ok(Array.isArray(signals));
  return {node,w,c,ctx,lag,signals,sequence:entry.sequence};
}

async function inspect(data,phase,probe=null) {
  const {node,w,c,ctx,lag,signals,sequence}=latest(data);
  if(target)assert.ok(lag);
  if(new Set(data.items.map(e=>e.progress.compute.stageId)).size>1) {
    const select=stages.getByLabel('选择分区与分支');
    const option=select.locator('option').filter({hasText:c.stageId+' / '+c.partitionId});
    await expect(option).toHaveCount(1);
    await select.selectOption(await option.getAttribute('value'));
  }
  const summary=panel.getByRole('group',{name:'分区提交与目标确认'});
  await expect(summary).toContainText(node+' / '+c.partitionId);
  await expect(summary).toContainText('计算头 '+c.committed);
  await expect(panel).toContainText('事件 '+ctx.eventId+' ·');
  await expect(panel.getByRole('slider')).toHaveAttribute('aria-valuetext',
    new RegExp('^'+String(ctx.observedAtMillis/1000).replace('.', '\\.')+' 秒 · '));
  const lane=panel.getByRole('button',{name:target?/^目标 A · 绑定 7/:/^计算提交/});
  const format=(n,unit)=>n==null?'未提供':n.toLocaleString('en-US')+' '+unit;
  await expect(lane.locator('b')).toHaveText(format(lag?.items,target?'笔':'条'));
  await expect(lane.locator('span').nth(1)).toHaveText(format(lag?.oldestMillis,'ms'));
  await lane.click();
  if(lag?.items>0) {
    assert.ok(signals.includes(target?'DELIVERY_LAG':'COMPUTE_LAG'));
    await expect(panel).toContainText(target?'目标待确认':'计算队列积压');
  }
  report.points.push({phase,node,sequence,probe,event:ctx.eventId,observedAtMillis:ctx.observedAtMillis,
    stage:c.stageId,owner:c.ownerEpoch,lag:lag??null,signals});
  await shot(stages,probe==null?phase:phase+'-'+probe);
  return w;
}

// 原时限内从 POST 起即查询。目标挂起由落盘标记唤醒，超时后的 GET 只用于解释故障。
// 计算现场没有预告 Worker 启动的标记，继续有限次串行读取，收到响应头即停止发起。
async function observeChannel() {
  await until('dispatched');
  const dispatch=read('dispatch.json');
  assert.equal(dispatch.run,id);
  const deadline=dispatch.sent+postBudget;
  const held=()=>target&&existsSync(file('observe'));
  const ended=()=>existsSync(file('channel-ended'))||(target&&existsSync(file('held.json')));
  const screenshots={during:0,diagnostic:0};
  let early=0,late=0,missingShot=false;
  while(!ended()) {
    const active=held();
    if(Date.now()<deadline) {
      if(++early>60&&!active) {
        await wait(20);
        continue;
      }
    } else {
      if(target&&!active) {
        await wait(20);
        continue;
      }
      if(++late>120)break;
    }
    const data=await query(true);
    const probe=report.probes.at(-1);
    probe.trigger=active?'held':'dispatch';
    const phase=probe.received<deadline?'during':'diagnostic';
    const item=latest(data);
    if(item) {
      const {ctx,signals,sequence,lag,c}=item;
      Object.assign(probe,{run:ctx.runId,event:ctx.eventId,node:ctx.nodeId,sequence,
        startMillis:ctx.startMillis,observedAtMillis:ctx.observedAtMillis,stage:c.stageId,
        partition:c.partitionId,owner:c.ownerEpoch,lag:lag??null,signals});
      if((!target||held())&&positiveLag(probe,target)&&screenshots[phase]<2) {
        await inspect(data,phase,probe.index);
        probe.displayed=true;
        screenshots[phase]++;
      }
    }
    if(!missingShot&&!probe.displayed&&(!target||!held())) {
      await shot(stages,phase+'-unavailable');
      missingShot=true;
    }
    if(target&&!active) {
      for(let i=0;i<10&&!held()&&!ended();i++)await wait(20);
    } else await wait(phase==='diagnostic'&&!target?400:200);
  }
  await until('channel-ready');
  report.timing=diagnose(report,dispatch,read('channel.json'),target?read('held.json'):null);
  report.gaps.push(...report.timing.gaps);
  writeFileSync(file('timing.json'),JSON.stringify({...report.timing,probes:report.probes},null,2)+'\n');
  await until('verified');
}

async function open(w) {
  const c=w.context;
  const path=base+'/events/'+c.eventId+'/windows/'+c.startMillis+'/'+w.branch+'/at/'+c.observedAtMillis;
  const [res]=await Promise.all([response(path),button(panel,'定位节点 '+c.nodeId).click()]);
  (report.originalReads??=[]).push({event:c.eventId,at:c.observedAtMillis,status:res.status()});
  report.originalStatus=res.status();
  if(res.status()===403) {
    await expect(stages).toContainText('无权访问，已清除');
    await expect(panel).toHaveCount(0);
    await shot(stages,'denied');
    return false;
  }
  if([404,409].includes(res.status())) {
    await expect(proof).toContainText('无法核实原时刻证据');
    await expect(button(proof,'限时取样')).toHaveCount(0);
    await button(proof,'返回分段进度').click();
    return false;
  }
  assert.equal(res.status(),200);
  const frame=(await res.json()).data;
  assert.deepEqual(frame.context,c);
  assert.equal(frame.branch,w.branch);
  assert.deepEqual(frame.targets,w.attempts);
  await expect(proof).toContainText('节点 '+c.nodeId+' · 事件 '+c.eventId);
  await expect(proof).toContainText('图修订 '+c.graph.graphRevision+' · 运行 '+id+' · '+c.observedAtMillis+' ms');
  return true;
}

async function startCapture(w) {
  const c=w.context;
  const beforeClick=Date.now();
  const [res]=await Promise.all([
    page.waitForResponse(r=>r.url()===origin+captures&&r.request().method()==='POST'&&
      r.request().postDataJSON().windowId===null),
    button(proof,'限时取样').click()
  ]);
  assert.equal(res.status(),200);
  const req=res.request(),body=req.postDataJSON();
  assert.ok(await req.headerValue('authorization')==='Bearer '+bearer);
  assert.deepEqual(body.target,{operationId:id,runScope:id,graphId:plan.graphId,version:plan.version,
    groupId:c.objectId,eventId:c.eventId,nodeId:c.nodeId,ownerEpoch:report.points.at(-1).owner});
  assert.equal(body.stop,false);
  const reply=await res.json();
  assert.equal(reply.reason,'ACTIVE');
  assert.ok(reply.sample&&reply.windowId);
  await expect(proof).toContainText('取样中 · 1 条');
  return {windowId:reply.windowId,target:body.target,sent:sent.get(req),beforeClick};
}

async function refreshActive() {
  const [res]=await Promise.all([response(runs),button(page,'刷新观测').click()]);
  assert.equal(res.status(),200);
  assert.ok(await res.request().headerValue('authorization')==='Bearer '+bearer);
  const run=parent(await res.json());
  assert.equal(run.instance,'RUNNING');
  assert.notEqual(run.cause,'MANAGED_INTERRUPTED');
  await expect(row).toContainText('运行版 '+plan.version);
}

async function checkSamplePermission(w,data,expired) {
  // 等原窗本次重新授权完成，再开始独立短窗，避免定期重读先于取样续读撤下原窗。
  const c=w.context;
  const path=base+'/events/'+c.eventId+'/windows/'+c.startMillis+'/'+w.branch+'/at/'+c.observedAtMillis;
  const [rechecked]=await Promise.all([response(path),refreshActive()]);
  assert.equal(rechecked.status(),200);
  const active=await startCapture(w);
  assert.notEqual(active.windowId,expired.windowId);
  const renewal=page.waitForResponse(r=>{
    if(r.url()!==origin+captures||r.request().method()!=='POST')return false;
    const request=r.request().postDataJSON();
    return request.windowId===active.windowId&&!request.stop;
  },{timeout:8000});
  mark('restrict');
  const denied=await renewal;
  const req=denied.request();
  assert.ok(await req.headerValue('authorization')==='Bearer '+bearer);
  assert.deepEqual(req.postDataJSON().target,active.target);
  assert.equal(denied.status(),200);
  const reply=await denied.json();
  const received=Date.now();
  assert.equal(reply.windowId,active.windowId);
  assert.equal(reply.reason,'REVOKED');
  assert.ok(reply.sample===null);
  await until('limited');
  const {switched}=read('limited.json');
  assert.ok(active.sent<=switched&&switched<=sent.get(req)&&sent.get(req)<=received&&received-active.sent<15000);
  await expect(stages).toContainText('无权访问，已清除');
  await expect(panel).toHaveCount(0);
  await expect(proof).toHaveCount(0);
  await expect(button(page,'清除样本')).toHaveCount(0);
  await expect(page.getByText(/取样中 ·/)).toHaveCount(0);
  await refreshActive();
  await shot(region('运行摘要'),'sample-denied');
  assert.deepEqual(await query(),data);
  await inspect(data,'limited');
  assert.equal(await open(w),false);
  assert.equal(report.originalStatus,403);
  report.sampleRevocation={switched,request:sent.get(req),received,reason:reply.reason,
    hasSample:false,sameWindow:true,runVisible:true};

  mark('restore');
  await until('restored');
  await refreshActive();
  assert.deepEqual(await query(),data);
  await inspect(data,'restored');
  assert.ok(await open(w));
  const next=await startCapture(w);
  assert.ok(next.windowId!==active.windowId&&next.windowId!==expired.windowId);
  assert.ok(read('restored.json').switched<=next.sent);
  report.freshCaptureBeforeManagedRevoke=true;
  return next;
}

async function exercise() {
  await page.goto(origin+'/?space='+space+'&view=run');
  await page.locator('#credential').fill(bearer);
  const [snapshot]=await Promise.all([response(runs),button(page,'连接工作台').click()]);
  assert.equal(snapshot.status(),200);
  parent(await snapshot.json());
  await expect(row).toContainText('运行版 '+plan.version);
  await stages.getByLabel('分段观测运行 ID').fill(id);
  mark('ready');
  await observeChannel();
  const settled=read('settled.json');
  assert.deepEqual(settled.runtimePlan,plan);
  const data=await query();
  assert.deepEqual(data,settled.progress);
  const w=await inspect(data,'settled');
  assert.ok(w);
  if(target) {
    const held=read('held.json');
    assert.ok(held.heldMillis>=1500);
    assert.equal(settled.verified.originalGets,1);
    assert.equal(settled.verified.httpPuts,2);
    const attempt=w.attempts.find(a=>a.original.targetId==='A');
    assert.deepEqual(attempt,settled.attempts.receipts.find(a=>a.original.targetId==='A'));
    assert.equal(attempt.sendCount,1);
    assert.equal(attempt.receipt,'CONFIRMED');
  }

  // 先确认从原运行返回同一列表项，再在同页等待宿主撤权，排除靠重新登录清空内容。
  await row.click();
  const detail=region('运行诊断');
  await expect(detail).toContainText('正式运行版 '+plan.version);
  await expect(detail).toContainText(id);
  await shot(detail,'run-detail');
  await button(detail,'返回运行总览').click();
  await expect(row).toBeFocused();
  report.runReturn=true;
  assert.deepEqual(await query(),data);
  await inspect(data,'returned');
  await shot(region('运行摘要'),'run-return');
  const available=await open(w);
  let managedWindow;
  if(available) {
    await button(proof,'返回分段进度').click();
    await expect(panel).toContainText('事件 '+w.context.eventId+' ·');
    await expect(panel.getByRole('group',{name:'分区提交与目标确认'}))
      .toContainText(w.context.nodeId+' / ');
    await expect(proof).toHaveCount(0);
    assert.ok(await open(w));
    report.nodeReturn=true;
    const started=Date.now();
    const expired=await startCapture(w);
    await expect(proof).toContainText('15 秒取样已结束，样本已清除 · 0 条',{timeout:21000});
    report.expiryMillis=Date.now()-started;
    assert.ok(report.expiryMillis>=15000);
    await expect(button(proof,'清除样本')).toHaveCount(0);
    managedWindow=await checkSamplePermission(w,data,expired);
    await expect(button(proof,'停止取样')).toBeVisible();
  } else {
    report.gaps.push('original-and-return','capture-expiry','active-capture-revocation','sample-permission-revocation');
    assert.deepEqual(await query(),data);
    await inspect(data,'before-revoke');
  }

  mark('can-revoke');
  // 只等已落盘的同次撤权回执。页面自行轮询并卸载，不提前手动刷新，不等后续重入查证。
  const end=(managedWindow?.beforeClick??Date.now())+15000;
  await until('revoke-confirmed',end);
  const revoke=read('managed-revoke.json');
  const remaining=()=>{
    const timeout=end-Date.now();
    assert.ok(timeout>0,'managed cleanup deadline missed');
    return {timeout};
  };
  await expect(row).toContainText('受管计算已中断',remaining());
  report.interruptedAt=Date.now();
  await expect(panel).toHaveCount(0,remaining());
  await expect(proof).toHaveCount(0,remaining());
  await expect(button(page,'清除样本')).toHaveCount(0,remaining());
  await expect(button(page,'停止取样')).toHaveCount(0,remaining());
  await expect(page.getByText(/取样中 ·/)).toHaveCount(0,remaining());
  const cleared=Date.now();
  report.clearedAt=cleared;
  if(managedWindow) {
    report.managedWindow={beforeClick:managedWindow.beforeClick,started:managedWindow.sent,
      sent:revoke.sent,received:revoke.received,result:revoke.result,cleared};
    writeFileSync(file('managed-clearance.json'),JSON.stringify({id,interruptedAt:report.interruptedAt,
      ...report.managedWindow},null,2)+'\n',{flag:'wx'});
    verifyClearance(managedWindow,revoke,cleared,id);
  }
  await shot(region('运行摘要'),'managed-cleared');
  // 后续 409、原命令查证与零新增外发仍需成功。父摘要由共享探针和页面分别核实。
  await until('revoked');
  const [refresh]=await Promise.all([response(runs),button(page,'刷新观测').click()]);
  assert.equal(refresh.status(),200);
  assert.equal(parent(await refresh.json()).cause,'MANAGED_INTERRUPTED');
  const after=await query();
  if(after) {
    assert.deepEqual(after,data);
    await expect(stages).toContainText('已撤下中断前的分段快照');
  }
  await expect(stages.getByRole('slider')).toHaveCount(0);
  await shot(region('运行摘要'),'interrupted');
  report.managedCleared=true;
  if(available)assert.ok(report.sampleRevocation&&report.freshCaptureBeforeManagedRevoke);
  assert.deepEqual(report.errors,[]);
  assert.ok(report.calls.every(([,method,path,status])=>
    (method==='GET'||(method==='POST'&&path===captures))&&status<500));
  if(!available)assert.ok(!report.calls.some(([,method])=>method==='POST'));
}

try {
  await exercise();
  report.finished=true;
} finally {
  writeFileSync(file('browser.json'),JSON.stringify(report,null,2)+'\n');
  await browser.close();
}
