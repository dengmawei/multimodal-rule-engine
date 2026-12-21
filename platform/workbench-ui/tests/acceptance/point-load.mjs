import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button} from './asset-flow.mjs';

// 只经代理读取本轮运行，不代替驱动解除故障，也不触发正式命令。
const {number,snapshot,token,output,stage,row}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome'});
const page=await browser.newPage();
const click=name=>button(page,name).click();
const panel=page.getByRole('region',{name:'运行诊断'});
const targets=panel.locator('.obs-targets');
const writes=[];
page.on('request',r=>{
  if(r.url().includes('/runs')&&r.method()!=='GET')writes.push(r.method());
});
try{
  await page.goto('http://127.0.0.1:'+number+'/?space='+snapshot.ref.spaceId+'&view=run&operation='+row.operationId+'&group=G1');
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  await expect(panel).toContainText(row.graphId,{timeout:15000});
  await expect(panel.locator('.obs-evidence')).toContainText(row.frames[0].frameDigest);
  await expect(panel.locator('.obs-evidence')).toContainText('偏移 '+row.sources[0].offset);
  const [head]=row.deliveries;
  for(const text of [head.effectId,head.attemptId,'当前运行段待结清 '+row.deliveryBacklog+' 笔',
                    stage==='backlog'?'回执待确认':head.receiptId]){
    assert.ok(text);
    await expect(targets).toContainText(text);
  }
  await click('暂停观察');
  await expect(panel).toContainText('观察已冻结');
  const views=stage==='backlog'?[[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]:[[390,844]];
  for(const [width,height] of views){
    await page.setViewportSize({width,height});
    await targets.evaluate(element=>element.scrollIntoView({block:'center'}));
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await page.screenshot({path:join(output,stage+'-'+width+'.png'),animations:'disabled'});
  }
  await click('返回实时');
  await expect(button(page,'暂停规则')).toBeEnabled();
  if(stage==='backlog'){
    await click('定位结果输出');
    await expect(panel.locator('.graph-node-selected')).toHaveAttribute('data-node-id',row.nodeId);
  }
  await click('返回运行总览');
  await page.getByLabel('关注阈值（秒）').fill('2');
  await page.getByLabel('查询正式运行').fill(row.graphId);
  await page.locator('button.obs-row').filter({hasText:row.operationId}).click();
  await expect(targets).toContainText(head.effectId);
  await expect(targets).toContainText('当前运行段待结清 '+row.deliveryBacklog+' 笔');
  assert.deepEqual(writes,[]);
  writeFileSync(join(output,stage+'.json'),JSON.stringify({stage,views,writes,row},null,2));
}catch(error){
  await page.screenshot({path:join(output,'failure-'+stage+'.png')});
  throw error;
}finally{await browser.close();}
