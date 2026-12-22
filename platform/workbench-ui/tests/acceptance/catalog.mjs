import {chromium, expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';

const {number,token,role,instance,space,output} = JSON.parse(readFileSync(0,'utf8'));
const csv = readFileSync('../contract-json/src/test/resources/source-catalog/v1/local/catalog.csv','utf8')
  .replaceAll('plant-a',space).replaceAll('kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ',instance);
const file = {name:'catalog.csv',mimeType:'text/csv',buffer:Buffer.from(csv)};
const browser = await chromium.launch({channel:'chrome',headless:true});
try {
  const page = await browser.newPage({viewport:{width:1440,height:900}});
  const button = name => page.getByRole('button',{name,exact:true});
  const label = name => page.getByLabel(name,{exact:true});
  const writes = [];
  page.on('response', r => { if (r.url().endsWith('/registrations')) writes.push(r.status()); });
  await page.goto('http://127.0.0.1:' + number + '/?view=ingress&space=' + space);
  await page.locator('#credential').fill(token);
  await button('连接工作台').click();
  await expect(page.getByText(instance,{exact:true})).toBeVisible({timeout:30000});
  await button('JSON 试解析').click();
  await button('将字段和修订套用到当前 Kafka 来源').click();
  await button('目录同步').click();
  await expect(button('导入文件')).toBeEnabled();
  await label('目录文件').setInputFiles(file);
  await expect(page.getByText('待映射 4 点')).toBeVisible();
  const ids = [];
  for (const id of ['D001','D002']) for (const code of ['inlet','outlet']) {
    ids.push(id+'-'+code);
    await label(id+' '+code+' 采集点 ID').fill(ids.at(-1));
  }
  await button('核对一级映射').click();
  await button('确认登记').click();
  if (role === 'reader') {
    await expect(page.getByRole('alert')).toContainText('无权');
    expect(writes).toEqual([403]);
  } else {
    await expect(page.getByRole('status')).toContainText('一级映射已确认');
    await label('目录文件').setInputFiles(file);
    await expect(page.getByText(/同版重读/)).toBeVisible();
    await expect(page.getByText('待映射 0 点')).toBeVisible();
    await expect(button('核对一级映射')).toHaveCount(0);
    expect(writes).toEqual([200]);
    for (const id of ids) await expect(page.getByText(id,{exact:true})).toBeVisible();
  }
  await page.screenshot({path:join(output,role+'.png'),fullPage:true});
  console.log(role,browser.version(),writes);
} finally {
  await browser.close();
}
