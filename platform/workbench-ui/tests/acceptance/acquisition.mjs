import {chromium, expect} from '@playwright/test';
import {readFileSync} from 'node:fs';

// 仅由独占联验进程经标准输入传递本轮身份，不把凭据放入命令行、截图或浏览器持久存储。
const {number, space, token} = JSON.parse(readFileSync(0, 'utf8'));
const browser = await chromium.launch({channel:'chrome', headless:true});
try {
  const page = await browser.newPage({viewport:{width:1366, height:900}});
  page.setDefaultTimeout(18000);
  await page.goto('http://127.0.0.1:' + number);
  await page.getByLabel('空间 ID').fill(space);
  await page.getByLabel('测试访问凭据').fill(token);
  const button = name => page.getByRole('button', {name, exact:true});
  await button('连接工作台').click();
  await button('数据接入').click();
  await page.getByLabel('分区', {exact:true}).selectOption('1');
  await button('采样预览').click();
  for (const i of [1, 2]) for (const field of ['de', 'nde']) {
    await page.getByLabel('D' + i + ' properties.' + field, {exact:true}).fill('cp' + i + field);
  }
  const catalog = page.getByRole('region', {name:'已登记目录'});
  const receipt = page.waitForResponse(r => r.url().endsWith('/registrations'));
  await button('登记 2 台设备、4 个采集点').click();
  expect((await receipt).status()).toBe(200);
  await expect(catalog.locator('tbody tr')).toHaveCount(4, {timeout:15000});
  for (const id of ['cp1de','cp1nde','cp2de','cp2nde']) await expect(catalog.getByText(id, {exact:true})).toBeVisible();
  if (process.env.ACQUISITION_SCREENSHOT) await page.screenshot({path:process.env.ACQUISITION_SCREENSHOT, fullPage:true});
  await page.setViewportSize({width:390,height:844});
  await page.getByLabel('起始位置').fill('3');
  await expect(button('登记 2 台设备、4 个采集点')).toHaveCount(0);
  await button('采样预览').click();
  await expect(page.getByText('解析失败 /properties/nde')).toBeVisible({timeout:15000});
  await expect(button('登记 2 台设备、4 个采集点')).toHaveCount(0);
  await button('查询目录').click();
  await expect(catalog.locator('tbody tr')).toHaveCount(4, {timeout:15000});
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
} finally {
  await browser.close();
}
