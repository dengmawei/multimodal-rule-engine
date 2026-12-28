import assert from 'node:assert/strict';
import {existsSync,readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as wait} from 'node:timers/promises';
import {chromium,expect} from '@playwright/test';

// 仅接受本轮管道中的临时身份和回环端口。凭据、原窗及捕获正文均不落盘。
const {mode,plan,space,bearer,port}=JSON.parse(readFileSync(0,'utf8'));
assert.ok(Number.isInteger(port)&&port>0&&port<65536);
const origin='http://127.0.0.1:'+port;
const file=name=>join(process.argv[2],name);
const read=name=>JSON.parse(readFileSync(file(name),'utf8'));
const mark=name=>writeFileSync(file(name),'',{flag:'wx'});
async function until(name) {
  const end=Date.now()+120000;
  while(!existsSync(file(name))) {
    assert.ok(Date.now()<end,'missing '+name);
    await wait(30);
  }
}

const id=plan.operationId, target=mode==='target';
const runs='/api/control/spaces/'+space+'/runs',base=runs+'/'+id;
const progress=base+'/progress?after=0&limit=16',captures=base+'/captures';
const report={mode,id,version:plan.version,calls:[],errors:[],gaps:[],captures:[],points:[]};
const browser=await chromium.launch({channel:'chrome',headless:true});
report.chrome=browser.version();
const page=await browser.newPage({viewport:{width:1440,height:1000}});
page.setDefaultTimeout(15000);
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
async function query() {
  await stages.getByLabel('分段观测运行 ID').fill(id);
  const [res]=await Promise.all([response(progress),button(stages,'查询分段进度').click()]);
  const data=await res.json();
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
async function inspect(data,phase) {
  if(!data?.items.length)return null;
  const node=target?'out0':'stats';
  const rows=data.items.filter(e=>e.progress.window.context.nodeId===node);
  if(!rows.length&&phase==='during')return null;
  assert.equal(rows.length,1,'expected one bounded observation for '+node);
  const {progress:p,signals}=rows[0],{window:w,compute:c}=p,ctx=w.context;
  assert.deepEqual(ctx.graph,{spaceId:space,graphId:plan.graphId,graphRevision:plan.graphRevision});
  assert.deepEqual([ctx.runId,c.runId,c.spaceId,c.version],[id,id,space,plan.version]);
  assert.ok(plan.stages.some(s=>s.stageId===c.stageId));
  if(data.items.length>1) {
    const select=stages.getByLabel('选择分区与分支');
    const option=select.locator('option').filter({hasText:c.stageId+' / '+c.partitionId});
    await expect(option).toHaveCount(1);
    await select.selectOption(await option.getAttribute('value'));
  }
  const summary=panel.getByRole('group',{name:'分区提交与目标确认'});
  await expect(summary).toContainText(node+' / '+c.partitionId);
  await expect(summary).toContainText('计算头 '+c.committed);
  await expect(panel).toContainText('事件 '+ctx.eventId+' ·');
  const binding=p.targets.find(t=>t.targetId==='A'&&t.bindingRevision==='7');
  if(target)assert.ok(binding);
  const lane=panel.getByRole('button',{name:target?/^目标 A · 绑定 7/:/^计算提交/});
  const lag=target?binding.backlog:c.queue;
  const format=(n,unit)=>n==null?'未提供':n.toLocaleString('en-US')+' '+unit;
  await expect(lane.locator('b')).toHaveText(format(lag?.items,target?'笔':'条'));
  await expect(lane.locator('span').nth(1)).toHaveText(format(lag?.oldestMillis,'ms'));
  await lane.click();
  if(lag?.items>0) {
    assert.ok(signals.includes(target?'DELIVERY_LAG':'COMPUTE_LAG'));
    await expect(panel).toContainText(target?'目标待确认':'计算队列积压');
  }
  report.points.push({phase,node,event:ctx.eventId,observedAtMillis:ctx.observedAtMillis,
    stage:c.stageId,owner:c.ownerEpoch,lag:lag??null,signals});
  await shot(stages,phase);
  return w;
}

async function open(w) {
  const c=w.context;
  const path=base+'/events/'+c.eventId+'/windows/'+c.startMillis+'/'+w.branch+'/at/'+c.observedAtMillis;
  const [res]=await Promise.all([response(path),button(panel,'定位节点 '+c.nodeId).click()]);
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

async function startCapture() {
  const [res]=await Promise.all([
    page.waitForResponse(r=>r.url()===origin+captures&&r.request().method()==='POST'),
    button(proof,'限时取样').click()
  ]);
  assert.equal(res.status(),200);
  const reply=await res.json();
  assert.equal(reply.reason,'ACTIVE');
  assert.ok(reply.sample);
  await expect(proof).toContainText('取样中 · 1 条');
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
  await until('observe');
  const querying=Date.now();
  const during=await query();
  const reply=report.calls.find(([,method,path])=>method==='GET'&&path===progress);
  assert.ok(reply);
  report.during={querying,received:reply[0]};
  report.duringStatus=reply[3];
  if(!during)await shot(stages,'during-unavailable');
  await inspect(during,'during');
  await until('verified');
  const settled=read('settled.json');
  assert.deepEqual(settled.runtimePlan,plan);
  const data=await query();
  assert.deepEqual(data,settled.progress);
  const w=await inspect(data,'settled');
  assert.ok(w);
  if(target) {
    const held=read('held.json');
    assert.ok(held.heldMillis>=1500);
    if(querying<held.start||report.during.received>held.end)report.gaps.push('missed-held-window');
    assert.equal(settled.verified.originalGets,1);
    assert.equal(settled.verified.httpPuts,2);
    const attempt=w.attempts.find(a=>a.original.targetId==='A');
    assert.deepEqual(attempt,settled.attempts.receipts.find(a=>a.original.targetId==='A'));
    assert.equal(attempt.sendCount,1);
    assert.equal(attempt.receipt,'CONFIRMED');
  }
  if(!report.points.some(p=>p.phase==='during'&&p.lag?.items>0&&p.lag.oldestMillis>0))
    report.gaps.push(target?'target-backlog-and-age':'compute-queue-and-age');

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
  if(available) {
    await button(proof,'返回分段进度').click();
    await expect(panel).toContainText('事件 '+w.context.eventId+' ·');
    await expect(panel.getByRole('group',{name:'分区提交与目标确认'}))
      .toContainText(w.context.nodeId+' / ');
    await expect(proof).toHaveCount(0);
    assert.ok(await open(w));
    report.nodeReturn=true;
    const started=Date.now();
    await startCapture();
    await expect(proof).toContainText('样本已清除 · 0 条',{timeout:21000});
    report.expiryMillis=Date.now()-started;
    assert.ok(report.expiryMillis>=15000);
    await expect(button(proof,'清除样本')).toHaveCount(0);
    await startCapture();
  } else {
    report.gaps.push('original-and-return','capture-expiry','active-capture-revocation','sample-permission-revocation');
    assert.deepEqual(await query(),data);
    await inspect(data,'before-revoke');
  }

  mark('can-revoke');
  await until('revoked');
  await expect(row).toContainText('受管计算已中断',{timeout:20000});
  await expect(panel).toHaveCount(0);
  await expect(proof).toHaveCount(0);
  await expect(button(page,'清除样本')).toHaveCount(0);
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
  // 受管撤权不等于样本读取权限被撤回，必须另有正在取样时的拒绝依据。
  if(available&&!report.captures.some(c=>c.reason==='REVOKED'&&!c.hasSample))
    report.gaps.push('sample-permission-revocation');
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
