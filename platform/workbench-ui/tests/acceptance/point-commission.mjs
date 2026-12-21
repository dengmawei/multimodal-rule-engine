import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button,definitions,fromDirectory,group} from './asset-flow.mjs';

// 真实代理和独占空间。只记录业务正文，不持久化认证头或浏览器上下文。
const {number,space,token,output,stage,row,source,samples,views}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome'});
const page=await browser.newPage({viewport:{width:1440,height:900}});
const click=name=>button(page,name).click();
const shot=name=>page.screenshot({path:join(output,name+'.png'),animations:'disabled'});
const report={stage};
async function connect(view){
  await page.goto('http://127.0.0.1:'+number+'/?space='+space+'&view='+view);
  await page.locator('#credential').fill(token);
  await click('连接工作台');
}
async function capture(path,action,status=200){
  const [response]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(path)),action()]);
  assert.equal(response.status(),status,path);
  return response.json();
}
async function register(){
  await connect('ingress');
  await page.getByLabel('分区',{exact:true}).selectOption('0');
  await page.getByLabel('采样条数').fill('2');
  report.preview=await capture('/acquisition/preview',()=>click('采样预览'));
  assert.equal(report.preview.stream.ref.sourceInstanceId,source);
  assert.deepEqual(report.preview.samples.map(s=>s.rawJson),samples);
  for(const i of [1,2])for(const key of ['de','nde']){
    await page.getByLabel('D'+i+' properties.'+key+' 采集点 ID').fill('cp'+i+key);
  }
  for(const round of ['first','repeat','conflict']){
    if(round==='conflict')await page.getByLabel('D2 properties.nde 采集点 ID').fill('occupied');
    await click('批量登记');
    report[round]=await capture('/acquisition/registrations',()=>click('确认登记'),round==='conflict'?409:200);
    if(round==='conflict')await expect(page.getByRole('alert')).toContainText('cp2nde');
    else await expect(page.getByRole('status')).toContainText('已确认登记 2 台设备、4 个单值点');
  }
  assert.deepEqual(report.first,report.repeat);
  await click('查看采集目录');
  await expect(page.getByText('4 个点',{exact:true})).toBeVisible();
  await shot('directory');
  await connect('assets');
  await definitions(page,false);
  await page.setViewportSize({width:390,height:844});
  await connect('ingress&source='+source+'&stream=pump-temperature&streamRevision=1&parserRevision=3');
  for(const i of [1,2]){
    await fromDirectory(page,i);
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await shot('return-'+i);
  }
  await page.setViewportSize({width:1440,height:900});
  await connect('assets');
  await group(page,false);
  await shot('assets');
}
async function monitor(){
  await connect('run&operation='+row.operationId+'&group=G1');
  const diagnosis=page.getByRole('region',{name:'运行诊断'});
  await expect(diagnosis).toContainText('正式运行版 V3',{timeout:20000});
  await expect(diagnosis).toContainText(row.eventId);
  await expect(diagnosis).toContainText(row.graphId);
  await expect(diagnosis.locator('.obs-evidence')).toContainText(row.frames[0].frameDigest);
  await expect(diagnosis.locator('.obs-evidence')).toContainText(row.sources[0].sourceInstance+' / 0 · 偏移 '+row.sources[0].offset);
  for(const m of row.members){
    await expect(diagnosis.locator('.obs-members')).toContainText(m.assetId+' · '+({VALID:'有效',EXPIRED:'到期'})[m.state]);
    await expect(diagnosis.locator('.obs-members')).toContainText(m.lastValidAt);
  }
  const targets=diagnosis.locator('.obs-targets');
  await expect(targets.locator(':scope > div')).toHaveCount(row.deliveries.length);
  for(const d of row.deliveries){
    const line=targets.locator(':scope > div').filter({hasText:d.effectId});
    for(const value of [d.outputId,d.attemptId,d.receiptId,d.payloadDigest,'已确认'])await expect(line).toContainText(value);
  }
  await click('暂停观察');
  await expect(diagnosis).toContainText('观察已冻结');
  if(row.cause==='MISSING'){
    await expect(diagnosis).toContainText('等待 P102');
    await click('定位成员关联');
    await expect(diagnosis.locator('.graph-node-selected')).toHaveAttribute('data-node-id',row.nodeId);
  }
  await diagnosis.locator('.obs-members').scrollIntoViewIfNeeded();
  await shot(stage);
  await click('返回实时');
  await expect(button(page,'暂停规则')).toBeEnabled();
  if(views){
    for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]){
      await page.setViewportSize({width,height});
      await diagnosis.locator('.obs-members').scrollIntoViewIfNeeded();
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      await shot('run-'+width);
    }
    await diagnosis.locator('.graph-node-handle').nth(1).click();
    await expect(diagnosis.locator('.graph-node-selected')).toHaveCount(1);
    await click('返回运行总览');
    await page.getByLabel('查询正式运行').fill(row.graphId);
    await page.locator('button.obs-row').filter({hasText:row.operationId}).click();
    await expect(diagnosis).toContainText(row.eventId);
  }
  await targets.scrollIntoViewIfNeeded();
  await shot(stage+'-receipts');
  report.observed=row;
}
try{
  if(stage==='register')await register();
  else await monitor();
  writeFileSync(join(output,stage+'.json'),JSON.stringify(report,null,2));
}catch(error){
  console.error(stage,await page.locator('[role=alert]').allTextContents());
  await shot('failure-'+stage);
  throw error;
}finally{await browser.close();}
