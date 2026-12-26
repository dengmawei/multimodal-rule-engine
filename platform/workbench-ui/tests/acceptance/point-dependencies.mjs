import {reviewPage, finishReview} from './proxy-review/record.mjs';
import {chromium, expect} from '@playwright/test';
import assert from 'node:assert/strict';
import {readFileSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {checkReport,reasons} from '../../src/graph/outputs/point-dependencies.js';

// 浏览器与 API 均只连接本轮回环代理。凭据从标准输入读取，不进 URL、截图和报告。
const {number, space, tokens, output, subscriptions} = JSON.parse(readFileSync(0, 'utf8'));
const origin = 'http://127.0.0.1:' + number;
const base = '/api/control/spaces/' + space + '/assets';
const dependencies = base + '/instances/P101/points/P101.dp/dependencies';
const preflight = base + '/point-preflight?previousRequest=publish';
const browser = await chromium.launch({channel: 'chrome', headless: true});
const report = {chrome: browser.version(), checks: []};

async function request(page, role, path, plan, status) {
  const result = await page.evaluate(async ({path, token, plan}) => {
    const response = await fetch(path, {
      method: plan ? 'POST' : 'GET', redirect: 'error',
      headers: {Authorization: 'Bearer ' + token, 'Content-Type': 'application/json'},
      body: JSON.stringify(plan)
    });
    return {status: response.status, body: await response.json()};
  }, {path, token: tokens[role], plan});
  assert.equal(result.status, status);
  report.checks.push({role, path, plan, ...result});
  return result.body;
}

async function inspect(role, width) {
  const page = await reviewPage(browser,role,{viewport: {width, height: 1000}});
  page.setDefaultTimeout(25000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.goto(origin + '/?space=' + space + '&view=assets&asset=P101');
  await page.locator('#credential').fill(tokens[role]);
  await page.getByRole('button', {name: '连接工作台', exact: true}).click();
  const row = page.locator('.asset-line').filter({hasText: 'P101.dp'});
  const response = page.waitForResponse(r => r.url() === origin + dependencies);
  await row.getByRole('button', {name: '影响与订阅'}).click();
  const received = await response;
  assert.equal(received.status(), 200);
  const detail = await received.json();
  assert.equal(detail.source, 'BOUND');
  assert.equal(detail.bindingRevision, '7');
  assert.equal(detail.spaceId, space);
  assert.equal(detail.restricted, role === 'viewer');
  const panel = page.getByRole('region', {name: '测点影响与订阅'});
  if (role === 'assets') {
    await expect(panel).toContainText('0.65 MPa');
    await expect(panel).toContainText('持有代次 2');
    await expect(panel).toContainText('上游来源 · 10');
    await expect(panel).toContainText('下游影响 · 1');
    await expect(panel.locator('.impact-path').first().locator('li')).toHaveCount(10);
    await expect(panel.locator('.impact-path').last()).toContainText('P101.extra');
    await expect(panel.locator('.impact-path').last()).toContainText('已预留');
    assert.equal(detail.activity.position, '2');
    if (subscriptions) {
      const readers = detail.activity.subscriptions;
      assert.deepEqual(readers.map(r => [r.mode,r.state,r.count,r.recovered]), [
        ['RESIDENT','CURRENT',2,0], ['FIRST','CURRENT',1,0], ['RESTORED','CURRENT',2,1]
      ]);
      await expect(panel.locator('.reader')).toHaveCount(3);
      await expect(panel).toContainText('已追平 · 补读 1 次');
    }
    for (const role of ['inlet', 'outlet']) {
      const edges = detail.upstream.filter(e => e.from.businessPointId === 'P101.' + role && e.phase === 'BOUND');
      assert.deepEqual(edges.map(e => e.kind).sort(), ['REQUIRED', 'STATE', 'TRIGGER', 'VALIDITY', 'VALUE']);
    }
    assert.equal(detail.downstream[0].phase, 'RESERVED');
    assert.equal(detail.downstream[0].to.businessPointId, 'P101.extra');
  } else {
    await expect(panel).toContainText('当前权限不显示影响路径和订阅明细。');
    await expect(panel).not.toContainText(/P101\.inlet|P101\.extra|0\.65|pressure|branches/);
    assert.deepEqual(detail.upstream, []);
    assert.deepEqual(detail.downstream, []);
    assert.equal(detail.activity, null);
  }
  assert.deepEqual(errors, []);
  await expect(page.locator('#credential')).not.toBeVisible();
  await page.screenshot({path: join(output, role + '.png'), animations: 'disabled'});
  if (role === 'assets') {
    await panel.locator('.impact-path').last().scrollIntoViewIfNeeded();
    await page.screenshot({path: join(output, 'pending.png'), animations: 'disabled'});
  }
  report[role] = {width, detail};
  return page;
}

try {
  const writer = await inspect('assets', 1440);
  const reader = await inspect('viewer', 390);
  const key = code => ({assetId: 'P101', businessPointId: 'P101.' + code});
  const directoryRevision = report.assets.detail.directoryRevision;
  const candidate = code => ({
    graphId: 'pressure', graphRevision: '8', directoryRevision,
    writes: [{point: key('dp'), pointCode: 'dp', type: 'FLOAT64', unit: 'MPa', create: false,
      nodeId: 'point', field: 'value', bindingRevision: '8',
      inputs: [{point: key(code), kind: 'TRIGGER', role: code}]}]
  });
  // 与发布页使用同一套修订和候选边校验。上游未绑定要阻断，已有绑定无需等待首个读数。
  async function preview(input, previous = true) {
    const plan = candidate(input);
    const path = previous ? preflight : base + '/point-preflight';
    return checkReport(await request(writer, 'assets', path, plan, 200), plan);
  }
  const missing = await preview('unbound');
  assert.deepEqual(missing.issues, ['UNBOUND_INPUT']);
  assert.match(reasons[missing.issues[0]], /尚未绑定/);
  const conflict = await preview('direct', false);
  assert.deepEqual(conflict.issues, ['POINT_PRODUCER_CONFLICT']);
  const upstream = await request(writer, 'assets', base + '/instances/P101/points/P101.direct/dependencies',
    undefined, 200);
  assert.equal(upstream.source, 'BOUND');
  assert.equal(upstream.activity, null);
  // 同图独立输出可用。读另一支时才与待决 STATE 边闭环。
  const valid = await preview('direct');
  assert.deepEqual(valid.issues, []);
  const cycle = await preview('extra');
  assert.deepEqual(cycle.issues, ['DEPENDENCY_CYCLE']);
  assert.deepEqual(cycle.cycle.map(e => e.phase + '/' + e.kind).sort(), ['CANDIDATE/TRIGGER', 'RESERVED/STATE']);
  const [first, last] = cycle.cycle;
  assert.deepEqual(first.from, last.to);
  assert.deepEqual(first.to, last.from);
  const stale = await request(writer, 'assets', preflight, {...candidate('direct'), directoryRevision: '6'}, 200);
  assert.ok(stale.issues.includes('STALE_DIRECTORY'));
  for (const denied of [await request(reader, 'viewer', preflight, candidate('extra'), 403),
                        await request(reader, 'denied', dependencies, undefined, 403)]) {
    assert.doesNotMatch(JSON.stringify(denied), /P101|pressure|branches|0\.65/);
  }
  assert.deepEqual(await request(writer, 'assets', dependencies, undefined, 200), report.assets.detail);
  writeFileSync(join(output, 'browser.json'), JSON.stringify(report, null, 2) + '\n');
} finally {
  await finishReview(browser);
}
