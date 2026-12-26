import {reviewPage, finishReview} from './proxy-review/record.mjs';
import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button} from './asset-flow.mjs';

const {number,token,snapshot,graph,nodes,root,output,denied,other}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await reviewPage(browser,'diagnosis',{viewport:{width:1440,height:1080}});
page.setDefaultTimeout(25000);
const space=snapshot.ref.spaceId;
const origin='http://127.0.0.1:'+number;
const path=origin+'/api/control/spaces/'+space+'/runs';
const request=(url,value)=>page.request.get(url,{headers:value?{Authorization:'Bearer '+value}:{}});
const advance=file=>writeFileSync(join(root,file),'ok',{flag:'wx'});
const click=label=>button(page,label).click();
const shot=name=>page.screenshot({path:join(output,name+'.png'),fullPage:true,animations:'disabled'});
const report={};
const detail=page.getByRole('region',{name:'运行诊断'});
const seen=[];
page.on('request',r=>{if(r.url().startsWith(path))seen.push(r.method());});

async function observe(cause,node,label,action){
  const response=page.waitForResponse(async r=>r.url()===path&&r.ok()&&(await r.json()).items[0]?.cause===cause);
  await action();
  const [row]=(await (await response).json()).items;
  assert.equal(row.graphId,graph);
  assert.equal(row.groupId,'G1');
  assert.equal(row.nodeId,node);
  assert.equal(row.version,'V3');
  assert.equal(row.latestVersion,'V4');
  assert.deepEqual(row.changes,['新增成员 P103','新增目标 B 绑定 1']);
  const list=page.locator('button.obs-row');
  await page.getByLabel('按首因筛选').selectOption(cause);
  await page.getByLabel('查询正式运行').fill(node);
  await expect(list).toHaveCount(1);
  await expect(list).toContainText(label);
  await list.click();
  await expect(detail.locator('.graph-node-selected')).toHaveAttribute('data-node-id',node);
  const proof=detail.getByRole('region',{name:'节点证据'});
  await expect(proof).toContainText(node);
  await expect(proof).toContainText(node===nodes.associate?'members':'result');
  await expect(button(proof,'限时取样')).toBeDisabled();
  await expect(detail.locator('.graph-node-selected button')).toBeFocused();
  await expect(detail).toContainText(row.reason);
  await expect(detail).toContainText(node);
  await click('定位'+(node===nodes.associate?'成员关联':'结果输出'));
  await expect(detail.locator('.graph-node-selected button')).toBeFocused();
  await expect(detail).toContainText(row.eventId);
  for(const text of ['正式运行版 V3','最新发布版 V4',...row.changes])await expect(detail).toContainText(text);
  const params=new URL(page.url()).searchParams;
  for(const [k,v] of Object.entries({operation:row.operationId,scope:row.runScope,version:row.version,
    group:row.groupId,graph,node,event:row.eventId}))assert.equal(params.get(k),v);
  assert.deepEqual(row.members.map(m=>m.assetId),['P101','P102']);
  await expect(detail).toContainText(row.frames[0].frameDigest);
  report[cause]=row;
  console.log(cause,node,row.eventId);
  return row;
}
async function next(name){
  await click('返回运行总览');
  advance(name);
  await click('刷新观测');
}
async function inspect(state){
  const [response]=await Promise.all([page.waitForResponse(r=>r.url().includes('/deliveries?')),click('查询原回执')]);
  assert.equal(response.status(),200);
  const result=await response.json();
  assert.equal(result.state,state);
  for(const [k,v] of new URL(response.url()).searchParams)assert.equal(result[k],v);
  if(state==='ACKNOWLEDGED')report.receiptId=result.receiptId;
  return response.url();
}
try{
  assert.equal((await request(path)).status(),401);
  for(const value of [denied,other])assert.equal((await request(path,value)).status(),403);
  await page.goto(origin+'/?space='+space+'&view=run');
  await page.locator('#credential').fill(token);
  const missing=await observe('MISSING',nodes.associate,'缺少成员',()=>click('连接工作台'));
  assert.equal(missing.members[0].state,'EXPIRED');
  assert.equal(missing.members[0].lastValidAt,'2026-01-01T00:00:00Z');
  await expect(detail).toContainText('P101 · 到期');
  await expect(detail).toContainText(missing.members[0].lastValidAt);
  await shot('MISSING');

  // 同一冻结运行从首页进入，往返不得换用最新发布版或覆盖原总览的筛选。
  await click('首页');
  await click('已核实异常 1');
  const home=page.getByRole('region',{name:'运行摘要'});
  await expect(button(home,'运行中实例 1')).toBeVisible();
  await expect(button(home,'等待成员的机组 1')).toBeVisible();
  await expect(button(home,'回执待查的机组 0')).toBeVisible();
  const selected=home.locator('button.obs-row');
  await expect(selected).toContainText(missing.eventId);
  await selected.click();
  await expect(detail).toContainText('正式运行版 V3');
  await expect(detail.locator('.graph-node-selected')).toHaveAttribute('data-node-id',nodes.associate);
  const target=Object.fromEntries(new URL(page.url()).searchParams);
  for (const [key,value] of Object.entries({space,graph,operation:missing.operationId,group:missing.groupId,
    scope:missing.runScope,version:missing.version,event:missing.eventId,node:nodes.associate})) {
    assert.equal(target[key],value);
  }
  await click('返回');
  await expect(button(home,'已核实异常 1')).toHaveAttribute('aria-pressed','true');
  await expect(selected).toHaveAttribute('aria-current','true');
  await shot('home-return');
  await click('查询运行状态');
  await expect(page.getByLabel('按首因筛选')).toHaveValue('MISSING');
  await expect(page.getByLabel('查询正式运行')).toHaveValue(nodes.associate);
  await selected.click();
  report.homeReturn={target,filter:'MISSING',query:nodes.associate};

  const pending=await observe('PENDING',nodes.output,'等待发布',()=>next('complete-members'));
  assert.equal(pending.commit,'COMMITTED');
  assert.equal(pending.deliveries[0].attemptId,undefined);
  await expect(detail).toContainText('尚未发送');
  await shot('PENDING');

  const unknown=await observe('UNKNOWN',nodes.output,'回执待确认',()=>next('send'));
  const [delivery]=unknown.deliveries;
  assert.equal(delivery.effectId,pending.deliveries[0].effectId);
  await expect(detail).toContainText(delivery.attemptId);
  // 同一运行从缺员变成回执未知，首页不能沿用旧首因，详情返回仍保留原目标和运行版。
  await click('首页');
  await expect(button(home,'等待成员的机组 0')).toBeVisible();
  await click('回执待查的机组 1');
  const range=page.getByLabel('关注范围'),filter=page.getByLabel('按交付目标筛选');
  await expect(range).toHaveValue('receipt');
  await filter.selectOption(delivery.targetId);
  await expect(selected).toHaveCount(1);
  await selected.click();
  const link=Object.fromEntries(new URL(page.url()).searchParams);
  for(const [key,value] of Object.entries({space,graph,operation:unknown.operationId,group:unknown.groupId,
    scope:unknown.runScope,version:unknown.version,event:unknown.eventId,node:nodes.output})) {
    assert.equal(link[key],value);
  }
  await expect(detail).toContainText(delivery.attemptId);
  await click('返回运行总览');
  await expect(selected).toBeFocused();
  await expect(range).toHaveValue('receipt');
  await expect(filter).toHaveValue(delivery.targetId);
  report.receiptReturn={link,range:await range.inputValue(),target:await filter.inputValue()};
  await shot('receipt-return');
  await selected.click();
  const url=await inspect('UNKNOWN');
  await expect(detail).toContainText('仍待核实');
  await shot('UNKNOWN');
  const wrong=new URL(url);
  wrong.searchParams.set('attemptId','another-attempt');
  assert.equal((await request(wrong.toString(),token)).status(),404);
  assert.equal((await request(url+'&groupId=G1',token)).status(),400);
  assert.equal((await request(url,denied)).status(),403);
  advance('target/lookup-resumed');
  assert.equal(await inspect('ACKNOWLEDGED'),url);
  await expect(detail).toContainText('已确认回执 '+report.receiptId);

  await click('返回运行总览');
  await click('清空筛选');
  const failed=await observe('FAILED',nodes.associate,'执行失败',async()=>{
    advance('persist');
    await click('刷新观测');
  });
  assert.equal(failed.commit,'NOT_COMMITTED');
  assert.equal(failed.delivery,'ACKNOWLEDGED');
  assert.equal(failed.deliveries[0].receiptId,report.receiptId);
  assert.equal(failed.sources[0].offset,'3');
  assert.equal(failed.frames[0].commitSeq,'3');
  await expect(detail).toContainText('EVENT_TIME_REGRESSION');
  await expect(detail).toContainText('此前分区提交');
  await shot('FAILED');
  assert.ok(seen.length>=6&&seen.every(m=>m==='GET'));
  writeFileSync(join(output,'browser.json'),JSON.stringify({...report,seen},null,2));
  advance('observed');
}catch(error){
  await shot('failure');
  console.error(await page.locator('[role=alert]').allTextContents());
  throw error;
}finally{await finishReview(browser);}
