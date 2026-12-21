import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button} from './asset-flow.mjs';

const {number,snapshot,token,output,root}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1440,height:960}});
page.setDefaultTimeout(20000);
const space=snapshot.ref.spaceId;
const origin='http://127.0.0.1:'+number;
const path=origin+'/api/control/spaces/'+space+'/runs';
const advance=file=>writeFileSync(join(root,file),'ok',{flag:'wx'});
const evidence=page.locator('.obs-evidence');
const targets=page.locator('.obs-targets');
const click=name=>button(page,name).click();
const shot=name=>page.screenshot({path:join(output,name+'.png'),fullPage:true,animations:'disabled'});
const report={checks:[]};
const traffic=[];
page.on('request',r=>{if(r.url().startsWith(path))traffic.push(r.method());});

async function observe(cause,action){
  const event=page.waitForResponse(async r=>{
    if(r.url()!==path||!r.ok())return false;
    const [row]=(await r.json()).items;
    return row.cause===cause;
  });
  await action();
  return (await (await event).json()).items[0];
}
async function inspect(state){
  await expect(button(page,'查询原回执')).toBeEnabled();
  const [response]=await Promise.all([page.waitForResponse(r=>r.url().includes('/deliveries?')),click('查询原回执')]);
  assert.equal(response.status(),200);
  const result=await response.json();
  assert.equal(result.state,state);
  const params=Object.fromEntries(new URL(response.url()).searchParams);
  for(const [k,v] of Object.entries(params))assert.equal(result[k],v);
  report.checks.push({params,result});
  return response.url();
}
try{
  assert.equal((await page.request.get(path)).status(),403);
  await page.goto(origin+'/?space='+space+'&view=run&operation=run-g1&group=G1');
  await page.locator('#credential').fill(token);
  const gap=await observe('GAP',()=>click('连接工作台'));
  assert.equal(gap.instance,'PAUSED');
  assert.equal(gap.reason,'PARTITION_REPLAY_GAP');
  report.recovery=gap.recovery;
  await expect(evidence).toContainText('mean / G1');
  await expect(evidence).toContainText('可恢复至 1');
  await expect(evidence).toContainText('需恢复至 3');
  await expect(evidence).toContainText('缺口 2–2 增量缺失');
  await expect(button(page,'查询原回执')).toHaveCount(0);
  await shot('gap');
  console.log('GAP',gap.recovery);
  advance('replay');

  const unknown=await observe('UNKNOWN',()=>click('刷新观测'));
  assert.equal(unknown.commit,'COMMITTED');
  assert.equal(unknown.delivery,'UNKNOWN');
  await expect(evidence).toContainText('可恢复至 4');
  await expect(evidence).not.toContainText('缺口');
  await expect(targets).toContainText('目标 A · 绑定 7');
  await expect(targets).toContainText('回执待确认');
  await expect(targets).toContainText('不会重新发送');
  const url=await inspect('UNKNOWN');
  await expect(targets).toContainText('仍待核实');
  await shot('unknown');
  const wrong=new URL(url);
  wrong.searchParams.set('attemptId','another-attempt');
  const refused=await page.request.get(wrong.toString(),{headers:{Authorization:'Bearer '+token}});
  assert.equal(refused.status(),404);

  // 只解除独立回执目标的查询故障，原业务效果已经落盘。
  advance('target/lookup-resumed');
  assert.equal(await inspect('ACKNOWLEDGED'),url);
  const receipt=report.checks[1].result.receiptId;
  await expect(targets).toContainText('已确认回执 '+receipt);
  await shot('lookup');
  advance('persist');
  const ack=await observe('NONE',()=>click('刷新观测'));
  const [delivery]=ack.deliveries;
  assert.deepEqual(delivery,{...unknown.deliveries[0],state:'ACKNOWLEDGED',receiptId:receipt});
  await expect(targets).toContainText('回执 '+receipt);
  await expect(button(page,'查询原回执')).toHaveCount(0);
  assert.ok(traffic.every(method=>method==='GET'));
  await shot('acknowledged');
  writeFileSync(join(output,'observation.json'),JSON.stringify({...report,delivery,traffic},null,2));
  console.log('ACKNOWLEDGED',delivery.attemptId);
  advance('observed');
}catch(error){
  await shot('failure-observation');
  console.error(await page.locator('[role=alert]').allTextContents());
  throw error;
}finally{
  await browser.close();
}
