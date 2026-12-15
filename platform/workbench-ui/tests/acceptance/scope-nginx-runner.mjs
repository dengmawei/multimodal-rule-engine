import {chromium, expect} from '@playwright/test';
import {readFile, writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
import {verifyPluginRequests} from './plugin-request-audit.mjs';

const config = JSON.parse(await readFile(process.argv[2], 'utf8'));
const facts = {scope:'real-Chrome-Nginx-two-organization-roles', steps:[], sessions:[]};
const pluginRequests = [];
let browser;
let stage = 'connect';

const graphUrl = (scope) => `${config.managementOrigin}/api/workbench/spaces/${scope.space}/graphs/${scope.graph}`;
const auth = (token) => ({Authorization:`Bearer ${token}`});

async function connect(page, space, token) {
  await page.goto(config.managementOrigin);
  await page.getByLabel('空间 ID').fill(space);
  await page.getByLabel('测试访问凭据').fill(token);
  await page.getByRole('button', {name:'连接工作台', exact:true}).click();
}

async function expectGraph(page, scope, token, status) {
  const response = await page.request.get(graphUrl(scope), {headers:auth(token)});
  assert.equal(response.status(), status);
  if (status === 200) assert.equal((await response.json()).graphId, scope.graph);
}

async function verifyPreview(page, scope, readOnly) {
  page.on('request', request => {
    if (new URL(request.url()).origin === config.pluginOrigin) pluginRequests.push(request);
  });
  const sessionResponse = page.waitForResponse(response => response.request().method() === 'POST'
    && new URL(response.url()).pathname.endsWith('/preview-sessions'));
  await page.locator('.operator-card').click();
  await expect(page.getByText('页面已就绪', {exact:true})).toBeVisible({timeout:30000});
  const opened = (await sessionResponse);
  assert.ok(opened.ok());
  const accepted = await opened.json();
  const sessionUrl = `${config.managementOrigin}/api/workbench/spaces/${scope.space}/preview-sessions/${accepted.sessionId}`;
  const active = await page.request.get(sessionUrl, {headers:auth(readOnly ? scope.readerToken : scope.token)});
  assert.equal(active.status(), 200);
  const session = await active.json();
  assert.equal(session.phase, 'ACTIVE');
  assert.equal(session.spaceId, scope.space);
  assert.equal(session.readOnly, readOnly);
  const apply = page.frameLocator('iframe[title="算子配置页面"]').locator('#apply');
  if (readOnly) await expect(apply).toBeDisabled();
  else await expect(apply).toBeEnabled();

  const pluginFrame = page.frames().find(frame => frame.parentFrame() === page.mainFrame()
    && frame.url().startsWith(config.pluginOrigin + '/'));
  assert.ok(pluginFrame);
  const isolation = await pluginFrame.evaluate(async () => {
    let parentDocumentDenied = false;
    try {
      void parent.document.documentElement;
    } catch (error) {
      parentDocumentDenied = error.name === 'SecurityError';
    }
    let workerRejected;
    try {
      workerRejected = (await fetch('/internal/worker/identity', {credentials:'omit'})).status === 404;
    } catch {
      // 资源页的 CSP 也可以在发送前拒绝连接，最终仍须核对插件入口不会代理 Worker。
      workerRejected = true;
    }
    return {parentDocumentDenied, workerRejected};
  });
  assert.deepEqual(isolation, {parentDocumentDenied:true, workerRejected:true});
  const workerRoute = await page.request.get(config.pluginOrigin + '/internal/worker/identity');
  assert.equal(workerRoute.status(), 404);
  await page.getByRole('button', {name:'关闭预览', exact:true}).click();
  await expect(page.getByText('服务已确认释放', {exact:true})).toHaveCount(1, {timeout:20000});
  facts.sessions.push({sessionId:session.sessionId, space:scope.space, readOnly});
}

try {
  browser = await chromium.launch({channel:'chrome', headless:true});
  const left = await browser.newPage();
  const right = await browser.newPage();
  const denied = await browser.newPage();

  stage = 'isolated-space-and-read-only';
  await connect(left, config.left.space, config.left.readerToken);
  await expect(left.getByRole('heading', {name:'算子目录'})).toBeVisible();
  await expectGraph(left, config.left, config.left.readerToken, 200);
  await expectGraph(left, config.right, config.left.readerToken, 403);
  const deniedChange = await left.request.post(`${config.managementOrigin}/api/workbench/spaces/${config.left.space}/graphs`, {
    headers:auth(config.left.readerToken), data:{requestId:'readonly-scope-check', title:'只读角色应拒绝'}
  });
  assert.equal(deniedChange.status(), 403);
  await verifyPreview(left, config.left, true);
  facts.steps.push(stage);

  stage = 'right-organization-writer';
  await connect(right, config.right.space, config.right.token);
  await expect(right.getByRole('heading', {name:'算子目录'})).toBeVisible();
  await expectGraph(right, config.right, config.right.token, 200);
  await expectGraph(right, config.left, config.right.token, 403);
  await expectGraph(right, config.right, config.left.token, 403);
  await verifyPreview(right, config.right, false);
  facts.steps.push(stage);

  stage = 'unauthorized-space-connection';
  await connect(denied, config.right.space, config.left.token);
  await expect(denied.getByRole('alert')).toContainText('FORBIDDEN');
  await expect(denied.getByRole('heading', {name:'算子目录'})).toHaveCount(0);
  facts.steps.push(stage);
  facts.pluginRequestsWithCompleteHeaders = await verifyPluginRequests(pluginRequests);
  assert.ok(facts.pluginRequestsWithCompleteHeaders >= 2);
  facts.complete = true;
} catch (error) {
  facts.failedStage = stage;
  await writeFile(config.privateFailureFile, error.stack ?? String(error));
  console.error('Scope verification did not complete at ' + stage);
  process.exitCode = 1;
} finally {
  await browser?.close();
  await writeFile(config.evidenceFile, JSON.stringify(facts, null, 2));
}
