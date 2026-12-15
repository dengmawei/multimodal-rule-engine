import {chromium,expect} from '@playwright/test';
import {readFile,writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {debugResponse,fillDebugFixture,openDebugEditor} from './debug-workspace.mjs';

const config = JSON.parse(await readFile(process.argv[2],'utf8'));
if (!config.expectedReport || !Object.keys(config.expectedReport).length || !Array.isArray(config.actions)) {
  throw new Error('请在受控夹具中指定 actions 和 expectedReport。');
}
const facts = {graphId:config.graphId,graphRevision:config.graphRevision,complete:false,phases:[]};
const browser = await chromium.launch({channel:'chrome',headless:true});
const context = await browser.newContext();
try {
  const page = await context.newPage();
  page.setDefaultTimeout(45000);
  // 核对 Chrome 导航实际取得的文件，防止 Nginx 指错构建目录仍因业务接口兼容而通过。
  const manifestPath = process.env.GEWU_DEBUG_UI_MANIFEST;
  const manifest = manifestPath ? JSON.parse(await readFile(manifestPath,'utf8')) : null;
  const responses = new Map();
  if (manifest) page.on('response',response => {
    const {origin,pathname} = new URL(response.url());
    if (origin === config.managementOrigin && Object.hasOwn(manifest.files,pathname)) responses.set(pathname,response);
  });
  await openDebugEditor(page,config);
  if (manifest) {
    const files = {};
    for (const [path,expected] of Object.entries(manifest.files)) {
      const response = responses.get(path);
      expect(response,'Chrome 未收到静态资源 '+path).toBeDefined();
      expect(response.status()).toBe(200);
      const payload = await response.body();
      const digest = createHash('sha256').update(payload).digest('hex');
      expect(digest,path).toBe(expected);
      files[path] = {status:response.status(),bytes:payload.length,sha256:digest};
    }
    facts.hostedUi = {zipSha256:manifest.zipSha256,files};
  }
  await fillDebugFixture(page,config.fixture,config.selectedNodeId,config.nodeSample);
  const view = await debugResponse(page,'创建隔离会话','/debug-requests/','POST');
  expect(view.graphId).toBe(config.graphId);
  expect(view.graphRevision).toBe(config.graphRevision);
  facts.sessionId = view.sessionId;
  facts.fixtureDigest = view.fixtureDigest;
  facts.requestId = view.requestId;
  const base = '/debug-sessions/' + view.sessionId;
  let current = view;
  for (const entry of config.actions) {
    const fixed = typeof entry === 'string';
    const action = fixed ? entry : entry.action ?? 'advance';
    expect(['advance','cancel']).toContain(action);
    const budget = fixed ? 1 : entry.maxAdvances;
    expect(Number.isSafeInteger(budget) && budget > 0 && budget <= 2048).toBe(true);
    if (!fixed) expect(entry.untilCursor != null || entry.untilPhase != null).toBe(true);
    const reached = () => !fixed && (entry.untilCursor == null || current.driverCursor === entry.untilCursor)
      && (entry.untilPhase == null || current.phase === entry.untilPhase);
    for (let i=0; i<budget && !reached(); i++) {
      current = await debugResponse(page,action==='advance' ? '推进一步' : '取消调试',base+'/'+action,'POST');
      expect(current.sessionId).toBe(view.sessionId);
      facts.phases.push({phase:current.phase,cursor:current.driverCursor,version:current.version,releaseState:current.releaseState});
    }
    if (!fixed) expect(reached(), '控制端未在预算内报告所需游标与状态').toBe(true);
  }
  await page.getByRole('button',{name:'规则编排',exact:true}).click();
  await page.getByRole('button',{name:'隔离调试',exact:true}).click();
  await page.getByLabel('查回方式').selectOption('request');
  await page.getByLabel('查回标识').fill(view.requestId);
  const reopened = await debugResponse(page,'查回调试','/debug-requests/'+view.requestId,'GET');
  expect(reopened.sessionId).toBe(view.sessionId);
  const result = await debugResponse(page,'查看调试报告',base+'/report','GET');
  expect(result).toMatchObject(config.expectedReport);
  await expect(page.getByRole('region',{name:'调试报告'})).toContainText('服务端记录 '+result.totalEffects+' 条效果');
  for (const field of ['execution','assertionStatus','businessCompleteness','captureCompleteness','totalEffects','truncated']) {
    facts[field] = result[field];
  }
  facts.complete = true;
} finally {
  await context.close();
  await browser.close();
  await writeFile(config.evidenceFile,JSON.stringify(facts,null,2));
}
