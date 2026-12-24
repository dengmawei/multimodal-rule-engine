import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';

const {number,space,token,output,explain}=JSON.parse(readFileSync(0,'utf8'));
const origin='http://127.0.0.1:'+number;
const browser=await chromium.launch({channel:'chrome'});
const viewport={width:1440,height:1040};
const page=await browser.newPage({viewport,recordVideo:explain?{dir:output,size:viewport}:undefined});
page.setDefaultTimeout(15000);
const click=name=>page.getByRole('button',{name,exact:true}).click();
const box=page.getByRole('dialog');
const shot=name=>page.screenshot({path:join(output,name+'.png')});
const response=async(path,name)=>{
  const [reply]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(path),{timeout:45000}),click(name)]);
  assert.ok(reply.ok(),path+' '+reply.status());
  return reply.json();
};
async function create(prefix,count){
  await box.getByLabel('生产组 ID 前缀').fill(prefix);
  await box.getByLabel('确认新增以上未完成的生产组').check();
  await click('创建 '+count+' 个生产组');
  await expect(box).toContainText('已确认 '+count+' / '+count+' 组',{timeout:30000});
}
try {
  await page.goto(origin+'/?space='+space+'&view=graph');
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  await page.getByLabel('新规则名称').fill('循环泵压差生产');
  const {graphId}=await response('/graphs','创建规则');
  await click('批量应用');
  for(const g of ['G1','G2'])await box.getByLabel('pressure-'+g+' ·').check();
  await expect(box.locator('.summary')).toContainText('98 台符合');
  await shot('initial');
  await click('排除 P061');
  await click('排除 P062');
  await click('核对 1 份方案');
  await expect(box).toContainText('生产 98 台 · 196 项绑定');
  await click('确认范围并写入草稿');
  const previous=await response('/saves','保存草稿');
  assert.equal(previous.phase,'COMMITTED');
  const url=origin+'/api/workbench/spaces/'+space+'/graphs/'+graphId;
  const headers={Authorization:'Bearer '+token};
  const before=await (await page.request.get(url,{headers})).json();
  assert.equal(JSON.parse(before.editorStateJson).pressureScope.members.length,98);
  await click('批量应用');
  await click('排除 P062');
  await click('快捷补绑');
  await expect(box).toContainText('D061.outlet → P061.outlet');
  await box.getByLabel(/确认此设备字段用于/).check();
  await response('/assets/bindings','确认绑定');
  await expect(box.locator('.summary')).toContainText('99 台符合');
  assert.deepEqual(await (await page.request.get(url,{headers})).json(),before);
  await box.getByLabel('pressure-G2 机组周期').selectOption('20');
  await box.getByLabel('筛选泵').fill('P061');
  const period=box.getByLabel('P061 周期');
  await period.selectOption('30');
  await period.selectOption('');
  await expect(box).toContainText('20 秒 · 机组继承');
  await period.selectOption('default');
  await expect(box).toContainText('15 秒 · 恢复默认');
  await period.selectOption('30');
  await box.getByLabel('按机组拆分').check();
  await click('核对 2 份方案');
  await expect(box).toContainText('新增 1 台');
  await expect(box).toContainText('生产 99 台 · 198 项绑定');
  await create('producer',2);
  await shot('split');
  await click('确认范围并写入草稿');
  const saved=await response('/saves','保存草稿');
  assert.equal(saved.phase,'COMMITTED');
  const read=await page.request.get(url,{headers});
  const doc=await read.json();
  assert.equal(doc.revision,saved.resultRevision);
  const plan=JSON.parse(doc.editorStateJson).pressureScope;
  assert.deepEqual(plan.excluded,['P062']);
  assert.deepEqual(plan.productionGroups.map(g=>g.revision),['1','1']);
  assert.equal(plan.members.length,99);
  const seconds=Object.fromEntries([15,20,30].map(s=>[s,plan.members.filter(m=>m.seconds===s).length]));
  assert.deepEqual(seconds,{15:60,20:38,30:1});
  await click('批量应用');
  await click('排除 P062');
  await box.getByLabel('统一一份').check();
  await click('核对 1 份方案');
  await create('unified',1);
  await shot('unified');
  if(explain){
    const {checkExplanations}=await import('./plan-explanation.mjs');
    await checkExplanations(page,url,headers,doc,output);
  }
  writeFileSync(join(output,'draft.json'),JSON.stringify({chrome:browser.version(),graphId,
    previousRevision:before.revision,previousCount:98,revision:doc.revision,analysis:doc.analysis.status,
    seconds,groups:plan.productionGroups},null,2));
} catch(e) {
  await shot('error');
  throw e;
} finally {
  await page.context().close();
  await browser.close();
}
