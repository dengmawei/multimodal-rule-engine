import {chromium, expect} from '@playwright/test';
import {readFile, writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';

const config = JSON.parse(await readFile(process.argv[2], 'utf8'));
const path = '/api/control/spaces/' + config.space + '/sample-starts';
const facts = {phase:config.phase, complete:false};
let browser;

async function login(token = config.userToken, space = config.space) {
  const page = await browser.newPage({viewport:{width:1280,height:960}});
  await page.goto(config.origin);
  await connect(page, token, space);
  return page;
}

async function connect(page, token, space) {
  await page.getByLabel('空间 ID').fill(space);
  await page.getByLabel('测试访问凭据').fill(token);
  const connectButton = page.getByRole('button', {name:'连接工作台', exact:true});
  const observationTab = page.getByRole('button',{name:'运行观察', exact:true});
  const upstreamUnknown = page.getByRole('alert').filter({hasText:/UNKNOWN|UNAVAILABLE/});
  await connectButton.click();
  await expect(observationTab.or(upstreamUnknown)).toBeVisible({timeout:25000});
  if (await upstreamUnknown.isVisible()) await connectButton.click();
  await expect(observationTab).toBeVisible({timeout:25000});
}

async function query(page, operation = config.operation) {
  await page.getByRole('button', {name:'运行观察', exact:true}).click();
  await page.getByLabel('运行操作 ID').fill(operation);
  await page.getByRole('button', {name:'查询运行'}).click();
}

function waitFor(page, text) {
  return expect(page.getByTestId('run-wait')).toContainText(text,{timeout:25000});
}

async function lookup(page, request) {
  const input = page.getByLabel('原启动请求 ID');
  if (!(await input.isVisible())) await page.getByText('启动与收尾',{exact:true}).click();
  await input.fill(request);
  const after = page.waitForResponse(response => new URL(response.url()).pathname === path + '/' + request);
  await page.getByRole('button',{name:'查询原启动',exact:true}).click();
  return after;
}

async function start(page) {
  await page.getByRole('button', {name:'规则编排', exact:true}).click();
  await page.getByLabel('规则 ID',{exact:true}).fill(config.graph);
  await page.getByRole('button',{name:'打开规则',exact:true}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 2');
  await page.getByRole('button',{name:'运行此修订',exact:true}).click();
  await page.getByLabel('任务 ID',{exact:true}).fill('period-browser-' + crypto.randomUUID());
  let accepted;
  const submissions = [];
  facts.startSubmissions = submissions;
  await page.route('**/sample-starts', async route => {
    if (route.request().method() !== 'POST') return route.continue();
    const requestId = route.request().postDataJSON().requestId;
    const response = await route.fetch({timeout:25000});
    const body = await response.json();
    submissions.push({requestId, status:response.status(), code:body.code ?? null});
    if (response.status() === 202) {
      accepted = body;
      // 后端已持久接纳，测试只丢弃浏览器接收的原写入响应。
      await route.abort('failed');
    } else {
      facts.startResponseCode = body.code;
      await route.fulfill({response});
    }
  });
  await page.getByRole('button',{name:'提交启动请求',exact:true}).click({clickCount:2});
  await expect(page.getByTestId('run-operation-unknown')).toBeVisible({timeout:25000});
  await expect.poll(() => submissions.length,{timeout:25000}).toBe(1);
  const requestId = submissions[0].requestId;
  let queried = await lookup(page, requestId);
  if (!accepted && queried.status() === 404) {
    // 只在权威查询暂无记录后复用原启动身份，继续验证可查询的持久回执。
    await page.getByRole('button',{name:'重试原启动',exact:true}).click();
    await expect.poll(() => submissions.length,{timeout:25000}).toBe(2);
    await expect(page.getByRole('button',{name:'查询原启动',exact:true})).toBeEnabled({timeout:25000});
    queried = await lookup(page, requestId);
  }
  assert.equal(queried.status(),200, JSON.stringify(submissions));
  const original = await queried.json();
  if (accepted) assert.deepEqual(original, accepted);
  else assert.equal(original.requestId, requestId);
  assert.ok(submissions.every(row => row.requestId === requestId));
  accepted = original;
  await expect(page.getByTestId('run-scope')).toHaveText(accepted.runScope,{timeout:25000});
  facts.accepted = accepted;
  facts.startPosts = submissions.length;
}

async function noWatermark(page) {
  await query(page);
  await waitFor(page,'等待来源水位线');
  await expect(page.getByLabel('来源分片')).toContainText('p0');
  await expect(page.getByText(/开放窗口/).first()).toBeVisible();
  await expect(page.getByTestId('run-result')).toHaveCount(0);
  await expect(page.getByTestId('run-release')).toContainText('释放尚未确认');
  if (config.graph) {
    const runScope = await page.getByTestId('run-scope').textContent();
    const fingerprint = await page.locator('dt').filter({hasText:'运行规范摘要'}).locator('xpath=following-sibling::dd').textContent();
    await page.getByRole('button',{name:'规则编排',exact:true}).click();
    await page.getByLabel('规则 ID',{exact:true}).fill(config.graph);
    await page.getByRole('button',{name:'打开规则',exact:true}).click();
    await page.getByLabel('规则名称',{exact:true}).fill('运行期间草稿修改');
    await expect(page.getByText('有未保存修改')).toBeVisible();
    await query(page);
    await expect(page.getByTestId('run-scope')).toHaveText(runScope);
    await expect(page.locator('dt').filter({hasText:'运行规范摘要'}).locator('xpath=following-sibling::dd')).toHaveText(fingerprint);
    facts.runSpecUnchangedWithDraft = true;
  }
}

async function finish(page) {
  await query(page);
  await waitFor(page,'等待收尾');
  assert.equal((await lookup(page,config.requestId)).status(),200);
  const endpoint = path + '/' + config.requestId + '/time-input/execution/finish';
  let accepted;
  const submissions = [];
  facts.finishSubmissions = submissions;
  await page.route(url => url.pathname===endpoint,async route => {
    const response = await route.fetch({timeout:25000});
    const body = await response.json();
    submissions.push({status:response.status(), code:body.code ?? null});
    if (response.status() === 200) {
      accepted = body;
      await route.abort('failed');
    } else {
      await route.fulfill({response});
    }
  });
  await page.getByRole('button',{name:'推进收尾',exact:true}).click({clickCount:2});
  await expect(page.getByTestId('run-operation-unknown')).toBeVisible({timeout:25000});
  assert.ok(accepted, JSON.stringify(submissions));
  const result = await lookup(page,config.requestId);
  const original = await result.json();
  assert.equal(original.runScope,accepted.runScope);
  assert.equal(original.phase,'COMPLETED');
  assert.equal(submissions.length,1);
  await expect(page.getByTestId('run-release')).toContainText('已取得释放证明',{timeout:25000});
  facts.completed = accepted;
  facts.finishPosts = submissions.length;
}

async function completed(page) {
  await query(page);
  await expect(page.getByTestId('run-result')).toHaveCount(4,{timeout:25000});
  const pin = await page.getByTestId('run-scope').textContent();
  for (const expected of ['24.00','12.00','42.00','18.00']) {
    await expect(page.getByTestId('run-result').filter({hasText:expected}).first()).toBeVisible();
  }
  await expect(page.getByText(/部分窗口 · 有效数据仅覆盖本次分析范围/)).toHaveCount(2);
  await expect(page.getByTestId('run-discards')).toContainText('迟到 1 条');
  await expect(page.getByTestId('run-discards')).toContainText('坏质量 1 条');
  await expect(page.getByTestId('run-release')).toContainText('已取得释放证明');
  if(config.screenshot) await page.screenshot({path:config.screenshot, fullPage:true});
  await page.getByLabel('结果条数').selectOption('1');
  await page.getByRole('button',{name:'查询运行'}).click();
  await expect(page.getByTestId('run-truncated')).toBeVisible({timeout:25000});
  await expect(page.getByTestId('run-result')).toHaveCount(1);

  let faults=0;
  const obs = url => url.pathname===path + '/observations/' + config.operation + '/time';
  await page.route(obs,route => {
    faults++;
    return route.fulfill({status:503, json:{code:'TIME_OBSERVATION_UNKNOWN'}});
  });
  await page.getByRole('button',{name:'查询运行'}).click();
  await expect(page.getByTestId('run-stale')).toBeVisible();
  await expect(page.getByTestId('run-scope')).toHaveText(pin);
  await page.unroute(obs);
  await page.reload();
  await connect(page,config.userToken,config.space);
  await page.getByRole('button',{name:'运行观察',exact:true}).click();
  await expect(page.getByTestId('run-scope')).toHaveText(pin,{timeout:25000});
  await expect(page.getByTestId('run-stale')).toHaveCount(0);
  facts.observeFaults = faults;
  facts.scopeAfterReload = pin;
}

async function access(page) {
  await query(page);
  await expect(page.getByTestId('run-scope')).toBeVisible({timeout:25000});
  await expect(page.getByText(/结果详情暂不可读/)).toBeVisible({timeout:25000});
  assert.equal((await lookup(page,config.requestId)).status(),403);
  await expect(page.getByRole('button',{name:'推进收尾',exact:true})).toHaveCount(0);
  let response = await page.request.post(config.origin + path + '/' + config.requestId + '/time-input/execution/finish',
    {headers:{Authorization:'Bearer ' + config.observerToken}});
  assert.equal(response.status(),403);
  await response.dispose();

  const peer = await login(config.peerToken, config.peerSpace);
  const otherScope = '/api/control/spaces/' + config.peerSpace + '/sample-starts/observations/' + config.operation + '/time';
  const check = peer.waitForResponse(res => new URL(res.url()).pathname === otherScope);
  await query(peer);
  assert.equal((await check).status(),404);
  await expect(peer.getByTestId('run-scope')).toHaveCount(0);
  response = await peer.request.get(config.origin + path + '/results/' + config.operation + '/time/20',
    {headers:{Authorization:'Bearer ' + config.peerToken}});
  assert.equal(response.status(),403);
  await response.dispose();
  facts.scopedControl = 403;
  facts.peerStatus = 404;
  facts.peerResults = 403;
}

async function lateControl(page) {
  await query(page, config.operation);
  const original = await page.getByTestId('run-scope').textContent();
  const endpoint = url => url.pathname === path + '/' + config.requestId;
  await page.getByText('启动与收尾',{exact:true}).click();
  for (const outcome of ['success','unknown']) {
    let release;
    let ready;
    const hold = new Promise(resolve => {release = resolve;});
    const responseReady = new Promise(resolve => {ready = resolve;});
    await page.route(endpoint, async route => {
      const response = await route.fetch({timeout:25000});
      ready(response.status());
      await hold;
      if (outcome === 'success') await route.fulfill({response});
      else await route.fulfill({status:503,json:{code:'START_RESULT_UNKNOWN'}});
    });
    await page.getByLabel('原启动请求 ID').fill(config.requestId);
    await page.getByRole('button',{name:'查询原启动',exact:true}).click();
    assert.equal(await responseReady,200);
    await query(page,config.otherOperation);
    await expect(page.getByTestId('run-scope')).not.toHaveText(original);
    const other = await page.getByTestId('run-scope').textContent();
    assert.ok(other);
    release();
    await expect(page.getByRole('button',{name:'查询原启动',exact:true})).toBeEnabled({timeout:25000});
    await expect(page.getByTestId('run-scope')).toHaveText(other);
    assert.equal(new URL(page.url()).searchParams.get('operation'), config.otherOperation);
    assert.equal(new URL(page.url()).searchParams.get('runRequest'), config.requestId);
    await expect(page.getByTestId('run-operation-unknown')).toHaveCount(0);
    await expect(page.getByText('请求未确认，请按原操作查询。',{exact:true})).toHaveCount(0);
    await page.unroute(endpoint);
    facts[outcome] = {keptScope:other, operation:config.otherOperation};
  }
  assert.equal((await lookup(page,config.requestId)).status(),200);
  await expect(page.getByTestId('run-scope')).toHaveText(original);
  facts.originalStillQueryable = original;
}

async function holdDelivery(page) {
  const endpoint = url => url.pathname === path + '/results/' + config.operation + '/time/delivery';
  let release;
  let ready;
  let fulfilled;
  const hold = new Promise(resolve => {release = resolve;});
  const responseReady = new Promise(resolve => {ready = resolve;});
  const responseFulfilled = new Promise(resolve => {fulfilled = resolve;});
  await page.route(endpoint, async route => {
    const response = await route.fetch({timeout:25000});
    ready({status:response.status(), body:await response.json()});
    await hold;
    await route.fulfill({response});
    fulfilled();
  });
  await query(page);
  const received = await responseReady;
  assert.equal(received.status,200);
  await expect(page.getByTestId('run-delivery')).toContainText('正在查询外部交付状态');
  await expect(page.getByTestId('run-result').first()).toBeVisible();
  await expect(page.getByText('当前使用平台捕获。',{exact:true})).toHaveCount(0);
  release();
  await responseFulfilled;
  await page.unroute(endpoint);
  facts.deliveryWhilePending = {captureVisible:true,captureOnly:false};
  return received.body;
}

async function delayedDelivery(page) {
  const summary = await holdDelivery(page);
  assert.equal(summary.targetId,null);
  await expect(page.getByTestId('run-delivery')).toHaveText('当前使用平台捕获。');
  const endpoint = url => url.pathname === path + '/results/' + config.operation + '/time/delivery';
  await page.route(endpoint, route => route.fulfill({status:503,json:{code:'TIME_DELIVERY_QUERY_UNKNOWN'}}));
  await page.getByRole('button',{name:'查询运行'}).click();
  await expect(page.getByTestId('run-delivery')).toHaveText('外部交付状态暂不可查。');
  await expect(page.getByTestId('run-result')).toHaveCount(4);
  facts.explicitlyUnbound = true;
  facts.errorDoesNotImplyCapture = true;
}

async function delivery(page, status) {
  const summary = await holdDelivery(page);
  assert.ok(summary.targetId);
  await expect(page.getByTestId('run-delivery')).toContainText('确认未知 ' + summary.unknown);
  const row = page.getByTestId('run-result').and(page.locator('[data-effect-id="' + config.effectId + '"]'));
  await row.getByRole('button',{name:'查看效果',exact:true}).click({timeout:25000});
  await expect(page.getByText(config.effectId,{exact:true})).toBeVisible();
  await expect(page.getByText(config.frameDigest,{exact:true})).toBeVisible({timeout:25000});
  await expect(page.locator('.run-effect dd').filter({hasText:status})).toBeVisible();
  if (config.receiptId) await expect(page.getByText(config.receiptId,{exact:true})).toBeVisible();
  facts.effectId = config.effectId;
  facts.frameDigest = config.frameDigest;
  facts.receiptId = config.receiptId || null;
  facts.deliverySummary = summary;
  facts.effectStatus = status;
}

async function sameDevice(primary) {
  await query(primary, config.primaryOperation);
  await expect(primary.getByTestId('run-quota')).toBeVisible({timeout:25000});
  const primaryScope = await primary.getByTestId('run-scope').textContent();
  const peer = await login(config.peerToken, config.peerSpace);
  await query(peer);
  await expect(peer.getByTestId('run-result').filter({hasText:'81.00'})).toContainText('D1',{timeout:25000});
  await expect(peer.getByTestId('run-result')).toHaveCount(1);
  await expect(peer.getByTestId('run-release')).toContainText('已取得释放证明');
  await expect(primary.getByTestId('run-result').filter({hasText:'81.00'})).toHaveCount(0);
  facts.primaryScope = primaryScope;
  facts.peerScope = await peer.getByTestId('run-scope').textContent();
  assert.notEqual(facts.primaryScope, facts.peerScope);
}

async function continuousObservation(page) {
  const reply = page.waitForResponse(response => new URL(response.url()).pathname ===
    path + '/observations/' + config.operation + '/time');
  await query(page);
  const response = await reply;
  assert.equal(response.status(), 200);
  const view = await response.json();
  assert.equal(view.run.operationId, config.operation);
  assert.equal(view.input.continuous, true);
  assert.deepEqual(view.input.retention, {retained:config.retained, capacity:config.capacity,
    backpressured:config.backpressured, reason:config.backpressured ? 'TIME_INPUT_RETENTION_QUOTA' : null});
  assert.equal(view.capture.pendingEffects, config.pendingCapture);

  await expect(page.getByTestId('run-scope')).toHaveText(view.run.runScope);
  await expect(page.getByTestId('run-source-retention')).toContainText(`${config.retained} / ${config.capacity} 个位置`);
  await expect(page.getByTestId('run-source-pressure')).toContainText(config.backpressured ? '来源保管额度已满' : '来源未报告保管背压');
  await expect(page.getByTestId('run-pending-capture')).toContainText('待捕获结果 ' + config.pendingCapture);
  assert.equal(view.calculation.detailComplete, false);
  await expect(page.getByTestId('run-detail-truncated')).toBeVisible();
  if (config.phaseLabel) await expect(page.locator('.run-heading strong')).toHaveText(config.phaseLabel);

  if (config.unknownDelivery != null) {
    await expect(page.getByTestId('run-delivery')).toContainText('确认未知 ' + config.unknownDelivery);
    if (config.pendingCapture > 0) await expect(page.getByTestId('run-quota')).toBeVisible();
    else await expect(page.getByTestId('run-quota')).toHaveCount(0);
  } else {
    assert.equal(view.capture.capturedEffects, config.totalEffects);
    await expect(page.getByTestId('run-truncated')).toBeVisible();
    await expect(page.getByTestId('run-delivery')).toContainText('当前使用平台捕获');
  }

  if (config.screenshot) await page.screenshot({path:config.screenshot, fullPage:true});
  facts.scope = view.run.runScope;
  facts.source = view.input.retention;
  facts.pendingCapture = view.capture.pendingEffects;
  facts.detailComplete = view.calculation.detailComplete;
  facts.delivery = await page.getByTestId('run-delivery').textContent();
}

async function industrialTemplate(page) {
  // 通过实际代理读取服务端捕获。浏览器证据独立记录效果号、字段展示和资源状态。
  const resultPath = path + '/results/' + config.operation + '/time/20';
  const observationPath = path + '/observations/' + config.operation + '/time';
  const received = page.waitForResponse(response => new URL(response.url()).pathname === resultPath);
  const observed = page.waitForResponse(response => new URL(response.url()).pathname === observationPath);
  await query(page);
  const view = await (await observed).json();
  const response = await received;
  assert.equal(response.status(), 200);
  assert.equal(new URL(response.url()).origin, config.origin);
  const stored = await response.json();
  assert.equal(stored.runScope, config.scope);
  assert.equal(stored.totalEffects, config.expectedRows.length);
  assert.equal(view.capture.committedEffects, stored.totalEffects);
  assert.equal(view.capture.pendingEffects, 0);
  assert.deepEqual(stored.effects.map(row => row.effectId), config.expectedRows.map(row => row.effectId));
  await expect(page.getByTestId('run-scope')).toHaveText(config.scope);
  await expect(page.getByTestId('run-result')).toHaveCount(config.expectedRows.length);
  for (const expected of config.expectedRows) {
    const effect = page.getByTestId('run-result').and(page.locator('[data-effect-id="' + expected.effectId + '"]'));
    await expect(effect).toBeVisible();
    for (const text of expected.text) await expect(effect).toContainText(text, {useInnerText:true});
    for (const [label, value] of Object.entries(expected.fields ?? {})) {
      const field = effect.locator('dl > div').filter({has:page.getByText(label, {exact:true})});
      await expect(field.locator('dd')).toHaveText(value);
    }
    for (const text of expected.absentText ?? []) await expect(effect).not.toContainText(text, {useInnerText:true});
  }
  await expect(page.getByTestId('run-release')).toContainText(config.expectedRelease);
  await expect(page.getByTestId('run-pending-capture')).toHaveText(/待捕获结果\s*0$/);
  await expect(page.getByTestId('run-delivery')).toContainText('当前使用平台捕获');
  if (config.screenshot) await page.screenshot({path:config.screenshot, fullPage:true});
  facts.scope = stored.runScope;
  facts.effectIds = stored.effects.map(row => row.effectId);
  facts.capture = view.capture;
  facts.sameOriginStatus = response.status();
  facts.release = await page.getByTestId('run-release').innerText();
  facts.presentation = await page.getByTestId('run-result').allInnerTexts();
}

try {
  browser = await chromium.launch({channel:'chrome',headless:true});
  const page = await login(config.phase==='access' ? config.observerToken : config.userToken);
  switch(config.phase) {
    case 'start': await start(page); break;
    case 'no-watermark': await noWatermark(page); break;
    case 'awaiting-r': await query(page); await waitFor(page,'等待恢复确认（R）'); break;
    case 'capture-pending': await query(page); await waitFor(page,'等待结果捕获'); break;
    case 'finish': await finish(page); break;
    case 'completed': await completed(page); break;
    case 'access': await access(page); break;
    case 'late-control': await lateControl(page); break;
    case 'delayed-delivery': await delayedDelivery(page); break;
    case 'delivery-unknown': await delivery(page,'目标确认未知'); break;
    case 'delivery-ack': await delivery(page,'目标确认已保护'); break;
    case 'same-device': await sameDevice(page); break;
    case 'industrial-template': await industrialTemplate(page); break;
    case 'continuous-source-pressure':
    case 'continuous-capture-pressure':
    case 'continuous-detail-truncated': await continuousObservation(page); break;
    case 'quota': await query(page); await expect(page.getByTestId('run-quota')).toBeVisible({timeout:25000});
      await expect(page.getByTestId('run-release')).toContainText('释放尚未确认'); break;
    default: throw new Error('UNKNOWN_WITNESS_PHASE');
  }
  facts.complete = true;
  facts.browserVersion = browser.version();
} catch (error) {
  facts.failure = error.name;
  await writeFile(config.privateFailureFile, String(error.stack));
  process.exitCode = 1;
} finally {
  await browser?.close();
  await writeFile(config.evidenceFile, JSON.stringify(facts,null,2));
  console.log(JSON.stringify({phase:facts.phase,complete:facts.complete}));
}
