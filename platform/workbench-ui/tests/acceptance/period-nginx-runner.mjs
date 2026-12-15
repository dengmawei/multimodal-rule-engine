import { chromium, expect } from '@playwright/test';
import { readFile, writeFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import { verifyPluginRequests } from './plugin-request-audit.mjs';

const config = JSON.parse(await readFile(process.argv[2], 'utf8'));
const prefix = '/api/workbench/spaces/' + config.spaceId;
const facts = { complete: false, graphId: config.graphId };
const requests = [];
let browser;
try {
  browser = await chromium.launch({ channel: 'chrome', headless: true });
  const page = await browser.newPage();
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

  const opening = page.waitForResponse(response => response.request().method() === 'POST'
    && new URL(response.url()).pathname === prefix + '/preview-sessions');
  await page.getByTestId('graph-node').filter({ hasText: 'gewu.industrial.period-temperature' })
    .getByRole('button', { name: '配置', exact: true }).click();
  facts.session = (await (await opening).json()).sessionId;
  const iframe = page.frameLocator('iframe[title="算子配置页面"]');
  const origin = iframe.getByRole('spinbutton', { name: '窗口原点（毫秒）' });
  await expect(origin).toHaveValue(String(config.windowOriginMillis + 1000), { timeout: 30000 });
  if (config.observerToken) {
    const original = facts.session;
    let deliver;
    let witness;
    const hold = new Promise(resolve => { deliver = resolve; });
    const waiting = new Promise(resolve => { witness = resolve; });
    const check = url => url.pathname.endsWith('/' + original + '/configuration-checks');
    await page.route(check, async route => {
      const response = await route.fetch({ timeout: 25000 });
      witness(response.status());
      await hold;
      await route.fulfill({ response }).catch(() => {});
    });
    await iframe.getByRole('button', { name: '校验', exact: true }).click();
    assert.equal(await waiting, 200);
    const stagedMillis = String(config.windowOriginMillis + 2000);
    await origin.fill(stagedMillis);
    await iframe.getByRole('button', { name: '应用到当前配置' }).click();
    await expect(iframe.locator('#status')).toHaveText('已暂存到工作台。');
    const replacement = page.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname === prefix + '/preview-sessions');
    const embedded = page.frames().find(frame => frame.parentFrame() && new URL(frame.url()).origin === config.pluginOrigin);
    assert.ok(embedded);
    await embedded.evaluate(() => location.reload()).catch(() => {});
    facts.session = (await (await replacement).json()).sessionId;
    assert.notEqual(facts.session, original);
    await expect(origin).toHaveValue(stagedMillis,{timeout:30000});
    deliver();
    await expect(iframe.locator('#status')).toHaveText('配置已加载。');
    await page.unroute(check);
    facts.reload = {retiredSession:original, currentSession:facts.session, retainedMillis:stagedMillis};
  }
  await origin.fill(String(config.windowOriginMillis));
  await iframe.getByRole('button', { name: '应用到当前配置' }).click();
  await expect(iframe.locator('#status')).toHaveText('已暂存到工作台。');
  await iframe.getByRole('button', { name: '校验', exact: true }).click();
  await expect(iframe.locator('#status')).toHaveText('校验返回：VALID');
  await page.getByRole('button', { name: '应用到节点', exact: true }).click();
  await expect(page.getByRole('dialog', { name: '节点配置' })).toHaveCount(0);
  const saving = page.waitForResponse(response => response.request().method() === 'POST'
    && new URL(response.url()).pathname === prefix + '/graphs/' + config.graphId + '/saves', { timeout: 55000 });
  await page.getByRole('button', { name: '保存草稿', exact: true }).click();
  const save = await saving;
  assert.equal(save.status(), 200);
  const receipt = await save.json();
  assert.equal(receipt.phase, 'COMMITTED');
  assert.equal(receipt.resultRevision, '2');
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 2');
  facts.savedRevision = receipt.resultRevision;
  facts.saveId = receipt.saveId;
  facts.windowOriginMillis = config.windowOriginMillis;
  facts.pluginRequestsWithCompleteHeaders = await verifyPluginRequests(requests);

  await expect(async () => {
    const response = await page.request.get(config.managementOrigin + prefix + '/preview-sessions/' + facts.session,
      { headers: { Authorization: 'Bearer ' + config.userToken } });
    try {
      assert.equal((await response.json()).phase, 'CLOSED');
    } finally {
      await response.dispose();
    }
  }).toPass({ timeout: 25000 });
  if (config.observerToken) {
    const reader = await browser.newPage();
    await reader.goto(config.managementOrigin);
    await reader.getByLabel('空间 ID').fill(config.spaceId);
    await reader.getByLabel('测试访问凭据').fill(config.observerToken);
    await reader.getByRole('button', {name:'连接工作台',exact:true}).click();
    await reader.getByRole('button', {name:'规则编排',exact:true}).click();
    await reader.getByLabel('规则 ID',{exact:true}).fill(config.graphId);
    await reader.getByRole('button',{name:'打开规则',exact:true}).click();
    await expect(reader.getByTestId('graph-revision')).toHaveText('修订 2');
    await reader.getByTestId('graph-node').filter({hasText:'gewu.industrial.period-temperature'})
      .getByRole('button',{name:'配置',exact:true}).click();
    const readFrame = reader.frameLocator('iframe[title="算子配置页面"]');
    await expect(readFrame.locator('#status')).toHaveText('配置已加载。',{timeout:25000});
    await expect(readFrame.getByRole('spinbutton',{name:'窗口原点（毫秒）'})).toBeDisabled();
    await expect(reader.getByRole('button',{name:'应用到节点',exact:true})).toBeDisabled();
    await reader.getByRole('button',{name:'关闭配置',exact:true}).click();
    await reader.close();
    facts.readOnly = true;
  }
  facts.browserVersion = browser.version();
  facts.complete = true;
} catch (error) {
  await writeFile(config.privateFailureFile, String(error.stack));
  facts.failureType = error.name;
  process.exitCode = 1;
} finally {
  await browser?.close();
  await writeFile(config.evidenceFile, JSON.stringify(facts, null, 2));
  console.log(JSON.stringify({ complete: facts.complete, session: facts.session }));
}
