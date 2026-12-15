import { chromium, expect } from '@playwright/test';
import { readFile, writeFile } from 'node:fs/promises';
import { verifyPluginRequests } from './plugin-request-audit.mjs';
import { verifySavedContractReport } from './saved-contract-report.mjs';

const config = JSON.parse(await readFile(process.argv[2], 'utf8'));
const facts = { graphId: config.graphId, complete: false };
const requests = [];
const browser = await chromium.launch({ channel: 'chrome', headless: true });
const context = await browser.newContext();
try {
  const page = await context.newPage();
  page.on('request', request => {
    if (new URL(request.url()).origin === config.pluginOrigin) requests.push(request);
  });
  await page.goto(config.managementOrigin);
  await page.getByLabel('空间 ID').fill(config.spaceId);
  await page.getByLabel('测试访问凭据').fill(config.userToken);
  await page.getByRole('button', { name: '连接工作台', exact: true }).click();
  await page.getByRole('button', { name: '规则编排', exact: true }).click();
  await page.getByLabel('规则 ID', { exact: true }).fill(config.graphId);
  await page.getByRole('button', { name: '打开规则', exact: true }).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  await page.getByTestId('graph-node').filter({ hasText: 'gewu.industrial.device-area-lookup' })
    .getByRole('button', { name: '配置', exact: true }).click();

  const iframe = page.frameLocator('iframe[title="算子配置页面"]');
  await expect(iframe.getByLabel('资产目录修订')).toHaveValue('asset-2026-12', { timeout: 30000 });
  const timer = iframe.getByRole('checkbox');
  await expect(timer).toBeChecked();
  await timer.uncheck();
  await iframe.getByRole('button', { name: '应用到当前配置' }).click();
  await expect(iframe.locator('#status')).toHaveText('已暂存到工作台。');
  await timer.check();
  const validation = page.waitForResponse(response => response.request().method() === 'POST'
    && new URL(response.url()).pathname.endsWith('/configuration-checks'), { timeout: 20000 });
  await iframe.getByRole('button', { name: '校验配置' }).click();
  const checked = await validation;
  facts.validationHttp = checked.status();
  expect(checked.ok()).toBe(true);
  // 记录服务端完成及浏览器显示两个独立事实。页面宿主自身仍按桥接超时处理迟到响应。
  await expect(iframe.locator('#status')).toHaveText('校验返回：VALID', { timeout: 15000 });
  facts.pluginRequests = await verifyPluginRequests(requests);
  await page.getByRole('button', { name: '关闭配置', exact: true }).click();
  await expect(page.locator('iframe[title="算子配置页面"]')).toHaveCount(0);
  facts.savedContractReport = await verifySavedContractReport(page, config);
  facts.complete = true;
} finally {
  await context.close();
  await browser.close();
  await writeFile(config.evidenceFile, JSON.stringify(facts));
}
