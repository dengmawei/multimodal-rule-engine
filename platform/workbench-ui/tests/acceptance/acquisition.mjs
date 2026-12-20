import {chromium, expect} from '@playwright/test';
import {readFileSync} from 'node:fs';

// 仅由本机隔离联验程序通过标准输入提供本轮身份。禁止记录口令、请求头或浏览器跟踪。
const {number, space, token, reader, denied} = JSON.parse(readFileSync(0, 'utf8'));
const browser = await chromium.launch({channel:'chrome', headless:true});
async function session(credential) {
  const page = await browser.newPage({viewport:{width:1440,height:900}});
  page.setDefaultTimeout(20000);
  await page.goto('http://127.0.0.1:' + number);
  await page.locator('#space').fill(space);
  await page.locator('#credential').fill(credential);
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'数据接入',exact:true}).click();
  return page;
}
async function sample(page, size) {
  await page.getByLabel('分区',{exact:true}).selectOption('1');
  await page.getByLabel('采样条数').fill(String(size));
  await page.getByRole('button',{name:'采样预览'}).click();
}
async function submit(page, status) {
  await page.getByRole('button',{name:'批量登记'}).click();
  const result = page.waitForResponse(response => response.url().endsWith('/acquisition/registrations'));
  await page.getByRole('button',{name:'确认登记'}).click();
  expect((await result).status()).toBe(status);
}
async function batch(page) {
  await sample(page, 3);
  for (const i of [1,2]) for (const key of ['de','nde']) {
    await page.getByLabel('D' + i + ' properties.' + key + ' 采集点 ID').fill('cp' + i + key);
  }
}
try {
  {
    const page = await session(denied);
    await expect(page.getByRole('alert')).toContainText('无权');
    await expect(page.getByLabel('授权连接')).toBeDisabled();
    await page.close();
  }
  {
    const page = await session(reader);
    await batch(page);
    await submit(page, 403);
    await expect(page.getByRole('alert')).toContainText('无权');
    await page.close();
  }

  const page = await session(token);
  await sample(page, 4);
  await expect(page.getByText(/位置 3 .*解析失败 .*properties\/nde/)).toBeVisible();
  await expect(page.getByRole('form',{name:'批量登记'})).toHaveCount(0);
  await batch(page);
  await expect(page.getByText('已选 2 台设备 · 4 个单值点')).toBeVisible();
  for (let round=0; round<2; round++) {
    await submit(page, 200);
    await expect(page.getByRole('status')).toContainText('已确认登记 2 台设备、4 个单值点');
  }
  await page.getByLabel('D2 properties.nde 采集点 ID').fill('occupied');
  await submit(page, 409);
  await expect(page.getByRole('alert')).toContainText('cp2nde');
  await page.getByRole('button',{name:'查看采集目录'}).click();
  await expect(page.getByText('4 个点',{exact:true})).toBeVisible();
  const catalog = page.getByRole('region',{name:'采集目录'});
  for (const id of ['cp1de','cp1nde','cp2de','cp2nde']) await expect(catalog.getByText(id,{exact:true})).toBeVisible();
  if (process.env.ACQUISITION_SCREENSHOT) await page.screenshot({path:process.env.ACQUISITION_SCREENSHOT, fullPage:true});
  await page.setViewportSize({width:390,height:844});
  await page.getByRole('button',{name:'返回采样'}).click();
  await page.getByLabel('起始位置').fill('3');
  await expect(page.getByRole('button',{name:'批量登记'})).toHaveCount(0);
  await page.getByRole('button',{name:'采样预览'}).click();
  await expect(page.getByText(/位置 3 .*解析失败 .*properties\/nde/)).toBeVisible({timeout:15000});
  await expect(page.getByRole('button',{name:'批量登记'})).toHaveCount(0);
  await page.getByRole('button',{name:'查看采集目录'}).click();
  await expect(catalog.getByText('4 个点',{exact:true})).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
  await page.getByLabel('筛选采集点').fill('D1');
  await page.getByRole('button',{name:/cp1de/}).click();
  await page.getByRole('button',{name:'进入绑定'}).click();
  await expect(page.getByRole('heading',{name:/待绑定采集点 cp1de/})).toBeVisible();
  await page.getByRole('button',{name:'取消并返回目录'}).click();
  await expect(page.getByLabel('筛选采集点')).toHaveValue('D1');
  await expect(page.getByRole('button',{name:/cp1de/,pressed:true})).toBeVisible();
  console.log('已核对分区 1 的位置 0–3、重复登记、点号冲突和 cp1de 往返。');
} finally {
  await browser.close();
}
