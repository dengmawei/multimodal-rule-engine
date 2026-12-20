import {chromium, expect} from '@playwright/test';
import {readFile, writeFile} from 'node:fs/promises';
import {dirname,join} from 'node:path';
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
  const custom = page.getByRole('button',{name:'打开自定义页面'});
  if (await custom.isVisible()) await custom.click();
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

async function verifyWorkspace() {
  const page = await browser.newPage();
  const {left,right,sharedReader,managementOrigin} = config;
  const response = await page.request.get(graphUrl(left), {headers:auth(sharedReader)});
  assert.equal(response.status(),200);
  const original = await response.json();
  const node = JSON.parse(original.graphJson).nodes[0].nodeId;
  const target = new URLSearchParams({space:left.space,view:'graph',graph:left.graph,revision:original.revision,node});
  await page.goto(managementOrigin+'/?'+target);
  for (let visit=0;visit<2;visit++) {
    if (visit) await page.reload();
    await expect(page.locator('#space')).toHaveValue(left.space);
    await expect(page.locator('#credential')).toHaveValue('');
    await page.locator('#credential').fill(sharedReader);
    const read=page.waitForResponse(row=>row.url()===graphUrl(left));
    await page.getByRole('button',{name:'连接工作台'}).click();
    assert.equal((await read).status(),200);
    await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id',node);
    await expect(page.getByRole('button',{name:'保存草稿'})).toBeDisabled();
  }

  // 只延迟已由真实服务返回的响应。客户端必须在新空间显示前取消旧查询。
  const pending=Promise.withResolvers(), release=Promise.withResolvers(), finished=Promise.withResolvers();
  await page.route('**/graph-directory',async route=>{
    if (!route.request().url().includes('/'+left.space+'/')) return route.continue();
    const result=await route.fetch();
    pending.resolve(result.status());
    await release.promise;
    await route.fulfill({response:result});
    finished.resolve();
  });
  await page.getByRole('button',{name:'算子管理'}).click();
  await page.getByRole('button',{name:'规则编排'}).click();
  assert.equal(await pending.promise,200);
  await page.getByRole('button',{name:'切换空间'}).click();
  await page.getByLabel('目标空间 ID').fill(right.space);
  await page.getByRole('button',{name:'确认切换'}).click();
  await page.getByRole('button',{name:'规则编排'}).click();
  await expect(page.locator('.rule-row')).toContainText(right.graph);
  release.resolve();
  await finished.promise;
  await expect(page.locator('.rule-row')).toHaveCount(1);
  await expect(page.locator('.rule-row')).toContainText(original.title);
  await expect(page.locator('body')).not.toContainText(left.graph);
  await page.locator('.rule-row').click();
  await expect(page.locator('.graph-header .mono')).toHaveText(right.graph);
  await page.getByRole('button',{name:'退出工作台'}).click();
  await page.goBack();
  await expect(page.locator('#credential')).toHaveValue('');
  await expect(page.locator('.graph-workbench')).toHaveCount(0);
  await expect(page.locator('body')).not.toContainText(original.title);
  // 只暂停浏览器定时器，避免在包服务重启中途把连接失败误判为撤权。鉴权仍使用服务端实时时钟。
  await page.clock.install();
  await page.clock.pauseAt(new Date(Date.now()+1000));
  await connect(page,right.space,sharedReader);
  await page.getByRole('button',{name:'规则编排'}).click();
  await page.locator('.rule-row').click();
  await expect(page.locator('.graph-header .mono')).toHaveText(right.graph);
  const root=dirname(process.argv[2]);
  await writeFile(join(root,'revoke-peer'),'');
  await expect.poll(async()=>readFile(join(root,'revoked')).then(()=>true,()=>false),{timeout:75000}).toBe(true);
  const rejected=page.waitForResponse(row=>row.url().endsWith('/operator-access'));
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  const revoked=(await rejected).status();
  assert.equal(revoked,403);
  await expect(page.getByRole('alert')).toContainText('已无权');
  await expect(page.locator('.graph-workbench')).toHaveCount(0);
  await expectGraph(page,right,sharedReader,403);
  await expectGraph(page,left,sharedReader,200);
  facts.workspace={direct:200,reload:200,sameTitle:true,delayedDirectory:200,logoutBack:true,revoked,complete:true};
  await page.close();
}

try {
  browser = await chromium.launch({channel:'chrome', headless:true});
  const left = await browser.newPage();
  const right = await browser.newPage();
  const denied = await browser.newPage();

  stage = 'isolated-space-and-read-only';
  await connect(left, config.left.space, config.left.readerToken);
  await left.getByRole('button',{name:'算子管理',exact:true}).click();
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
  await right.getByRole('button',{name:'算子管理'}).click();
  await expect(right.getByRole('heading', {name:'算子目录'})).toBeVisible();
  await expectGraph(right, config.right, config.right.token, 200);
  await expectGraph(right, config.left, config.right.token, 403);
  await expectGraph(right, config.right, config.left.token, 403);
  await verifyPreview(right, config.right, false);
  facts.steps.push(stage);
  if (config.sharedReader) {
    stage = 'shared-reader-direct-reload-switch-late-read-logout-back';
    await verifyWorkspace();
    facts.steps.push(stage);
  }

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
