import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir} from 'node:fs/promises';

let server;
const url = 'http://127.0.0.1:58659/tests/fixtures/output-panel.html';
const evidence = process.env.OUTPUT_EVIDENCE;
async function capture(page, name) {
  if (evidence) {
    await mkdir(evidence,{recursive:true});
    await page.screenshot({path:evidence+'/'+name+'.png',fullPage:true});
  }
}
test.beforeAll(async () => {
  server = await createServer({server:{host:'127.0.0.1',port:58659,strictPort:true}});
  await server.listen();
});
test.afterAll(async () => { await server?.close(); });

test('逐目标切换、必填阻断与原时间',async ({page}) => {
  await page.setViewportSize({width:1300,height:800});
  await page.goto(url);
  const nav = page.getByRole('navigation');
  await expect(nav.getByRole('button')).toHaveText([/泵压差测点.*5 次/,/实时采集.*5 次/,/变化通知.*4 次/,/定时汇报.*2 次/]);
  await expect(page.locator('summary')).toHaveText([/计划 5 s .*原时间 4 s/,/计划 10 s .*原时间 8 s/]);
  await expect(page.locator('pre').first()).toContainText('"dp": "0.75"');
  await capture(page,'period');

  await page.getByLabel('发布策略').selectOption('ON_CHANGE');
  await expect(page.getByRole('alert')).toContainText('比较字段');
  await page.getByRole('checkbox',{name:'dp'}).check();
  await expect(page.getByText('拟发送 4 次')).toBeVisible();
  await page.getByLabel('发布策略').selectOption('EVERY_RESULT');
  await expect(page.getByText('拟发送 5 次')).toBeVisible();
  await nav.getByText('变化通知 HTTP').click();
  await page.getByLabel('映射 note').selectOption('');
  await expect(page.getByRole('alert')).toContainText('note 是必填项');
  await expect(page.getByRole('status')).toContainText('阻止发布');
  await capture(page,'missing');

  await nav.getByText('泵压差测点').click();
  await expect(page.getByText('拟更新 5 次')).toBeVisible();
  await capture(page,'point-updates');
  await expect(page.getByLabel('发布策略')).toHaveCount(0);
  await nav.getByText('变化通知 HTTP').click();
  await expect(page.getByLabel('映射 note')).toHaveValue('');
  await page.getByLabel('映射 note').selectOption('remark');
  await expect(page.getByRole('status')).toContainText('待正式预检');
  await page.getByLabel('授权目标').selectOption('demo-each');
  await expect(page.getByRole('alert')).toContainText('重复写入');
});

test('百泵草稿只记录意图，恢复直报对象触发冲突',async ({page}) => {
  const requests = [];
  page.on('request',r => {
    if (r.method() !== 'GET' || ['fetch','xhr'].includes(r.resourceType())) requests.push(r.url());
  });
  await page.goto(url+'?batch');
  await expect(page.getByRole('alert')).toContainText('缺失测点');
  await page.getByRole('button',{name:/确认随发布建点 1/}).click();
  await expect(page.getByText('拟复用 98 · 拟新建 1 · 排除 1 · 冲突 0')).toBeVisible();
  await capture(page,'points');
  await page.getByText('恢复 P062').click();
  await expect(page.getByRole('alert')).toContainText('直报');
  await page.getByText('排除 P062').click();
  await expect(page.getByRole('alert')).toHaveCount(0);
  await page.getByText('撤销拟新建').click();
  await expect(page.getByRole('alert')).toContainText('缺失测点');
  expect(requests).toEqual([]);
});

test('窄屏只读可切换查看，编辑禁用',async ({page}) => {
  await page.setViewportSize({width:390,height:844});
  await page.goto(url+'?readonly');
  await page.getByRole('navigation').getByText('变化通知 HTTP').click();
  await expect(page.getByLabel('映射 note')).toBeDisabled();
  await expect(page.getByLabel('发布策略')).toBeDisabled();
  expect(await page.evaluate(() => document.body.scrollWidth)).toBeLessThanOrEqual(390);
  await capture(page,'readonly');
});
