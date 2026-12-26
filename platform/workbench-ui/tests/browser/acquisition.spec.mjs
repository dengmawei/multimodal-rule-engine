import {test, expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir} from 'node:fs/promises';

let vite, root;
const sample = (i, nde = 41) => ({deviceId:'D' + i,timestamp:1767225600000,properties:{de:i===1 ? 10 : 40,nde}});
const button = (page,name) => page.getByRole('button',{name,exact:true});
const input = (page, name) => page.getByLabel(name,{exact:true});
test.beforeAll(async () => {
  vite = await createServer({server:{host:'127.0.0.1',port:0}});
  await vite.listen();
  root = 'http://127.0.0.1:' + vite.httpServer.address().port + '/';
});
test.afterAll(async () => vite?.close());

async function setup(page) {
  const state = {instance:'tempA', rows:[sample(1),sample(2,42),sample(1)], denied:false, next:200,
    catalog:null, writes:[], paused:null, stale:false};
  await page.route('**/workbench-runtime.json', route => route.fulfill({json:{pluginOrigin:'http://localhost:4567'}}));
  await page.route(root + 'api/**', async route => {
    const url = new URL(route.request().url());
    const send = (json,status=200) => route.fulfill({json,status});
    if (url.pathname.endsWith('/operator-access')) return send({
      spaceId:'plant-a', actorId:'operator', manage:false,upload:false,graphWrite:false
    });
    if (!url.pathname.includes('/acquisition/')) return send({items:[],nextAfter:null});
    if (state.denied) return send({code:'FORBIDDEN'},403);
    switch (url.pathname.split('/').pop()) {
      case 'topics': return send({topics:state.topics ?? ['temperature','backup'], password:'PRIVATE-CONNECTION'});
      case 'source': {
        const topic = url.searchParams.get('topic');
        const topicId = topic === 'temperature' ? state.instance : 'archive';
        if (state.disconnected) return send({code:'SOURCE_UNAVAILABLE'},503);
        return send({topic,topicId,clusterId:'lab',sourceInstanceId:'kafka.lab.' + topicId,
          partitions:[0,1],observation:state.observation});
      }
      case 'preview': {
        const {stream, partition, limit, position} = route.request().postDataJSON();
        if (state.paused) await state.paused;
        const samples = state.rows.slice(0,limit).map((row,i) => {
          const source = {stream:stream.ref,partition,position:String(BigInt(position)+BigInt(i))};
          const pointer = typeof row.properties.nde === 'string' ? '/properties/nde' : null;
          const readings = pointer ? [] : stream.fields.map(field => ({
            source,deviceId:row.deviceId,timestampMillis:String(row.timestamp),field,
            value:{kind:'float64',data:{value:String(row.properties[field.pointCode])}}
          }));
          return {partition,position:source.position,rawJson:JSON.stringify(row),pointer,readings};
        });
        return send({stream,samples});
      }
      case 'registrations': {
        const body = route.request().postDataJSON();
        state.writes.push(body);
        if (state.next === 403) return send({code:'FORBIDDEN'},403);
        if (state.next === 409) return send({code:'ACQUISITION_POINT_CONFLICT'},409);
        const points = body.devices.flatMap(({deviceId,points}) => points.map(point => ({deviceId,...point})));
        state.catalog = {stream:body.stream,points,nextAfter:null};
        if (state.next === 503) return send({code:'RESULT_UNKNOWN'},503);
        return send({stream:body.stream,devices:body.devices});
      }
      case 'catalog': {
        if (!state.catalog) return send({code:'STREAM_NOT_FOUND'},404);
        const response = structuredClone(state.catalog);
        if (state.stale) response.stream.ref.parserRevision = '4';
        return send(response);
      }
      default: return send({code:'NOT_FOUND'},404);
    }
  });
  return state;
}

async function login(page) {
  await page.goto(root + '?space=plant-a&view=ingress');
  await page.locator('#credential').fill('U'.repeat(40));
  await button(page,'连接工作台').click();
  await expect(page.getByRole('heading',{name:'Kafka 来源'})).toBeVisible();
}
async function prepare(page) {
  await button(page,'采样预览').click();
  await expect(page.getByText('已选 2 台设备 · 4 个单值点')).toBeVisible();
  for (const id of [1,2]) for (const key of ['de','nde']) {
    await input(page,'D'+id+' properties.'+key+' 采集点 ID').fill('cp'+id+key);
  }
}
async function submit(page) {
  await button(page,'批量登记').click();
  await button(page,'确认登记').click();
}
async function capture(page,name) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(page.viewportSize().width);
  if (process.env.INGRESS_EVIDENCE) {
    await mkdir(process.env.INGRESS_EVIDENCE,{recursive:true});
    await page.screenshot({path:process.env.INGRESS_EVIDENCE + '/' + name + '.png',
      fullPage:name.startsWith('preview') && page.viewportSize().width >= 1000,animations:'disabled'});
  }
}

for (const width of [1440,390]) {
  test('独立与混合压力试解析、停更和原文备份独立显示 ' + width,async ({page}) => {
    await page.setViewportSize({width,height:900});
    const state = await setup(page);
    const now = Date.parse('2026-12-22T02:03:04Z');
    await page.clock.install({time:now});
    state.observation = {
      formatVersion:1,source:{spaceId:'plant-a',sourceInstanceId:'kafka.lab.tempA'},
      reception:{state:'RECEIVING',observedAtMillis:String(now),validUntilMillis:String(now+60000)},
      backup:{state:'DISABLED',observedAtMillis:String(now),validUntilMillis:String(now+120000)}
    };
    await login(page);
    const reception = page.locator('dl div').filter({hasText:'实时接收'});
    const backup = page.locator('dl div').filter({hasText:'原始备份'});
    await expect(reception).toContainText('接收中');
    await expect(backup).toContainText('已关闭');
    await button(page,'JSON 试解析').click();
    const trial = page.getByRole('region',{name:'JSON 试解析'});
    await expect(trial).toContainText('0.40 MPa');
    await expect(trial).toContainText('properties.inlet');
    await capture(page,'preview-local-'+width);
    await button(page,'混合来源').click();
    await expect(trial).toContainText('0.50 MPa');
    await expect(trial).toContainText('properties.p_in');
    const editor = input(page,'样本 JSON');
    const raw = (await editor.inputValue()).replace('0.50','0.40');
    await editor.fill(raw);
    await button(page,'试解析').click();
    await expect(trial).toContainText('0.40 MPa');
    await editor.fill(raw.slice(0,-1));
    await button(page,'试解析').click();
    await expect(trial).toContainText('试解析失败');
    await expect(trial).toContainText('上次成功记录');
    await expect(trial).toContainText('0.40 MPa');
    await page.clock.fastForward(61000);
    await expect(reception).toContainText('停更 · 未知');
    await expect(reception).toContainText('10:03:04');
    await expect(backup).toContainText('已关闭');
    await capture(page,'preview-stale-'+width);
    state.disconnected = true;
    await button(page,'刷新来源').click();
    await expect(page.getByText(/Kafka 来源暂不可用/)).toBeVisible();
    await expect(reception).toContainText('10:03:04');
    await expect(backup).toContainText('未知');
    await capture(page,'interrupted-'+width);
    state.disconnected = false;
    state.observation.reception = {state:'RECEIVING',observedAtMillis:String(now+60000),
      validUntilMillis:String(now+120000)};
    await button(page,'刷新来源').click();
    await expect(reception).toContainText('接收中');
    await expect(reception).toContainText('10:04:04');
    state.observation.backup = {state:'ENABLED',observedAtMillis:String(now+60000),
      validUntilMillis:String(now+120000)};
    await button(page,'刷新来源').click();
    await expect(backup).toContainText('已启用');
    await expect(reception).toContainText('接收中');
    await capture(page,'recovered-'+width);
    state.instance = 'tempC';
    await button(page,'刷新来源').click();
    await expect(page.getByText('kafka.lab.tempC')).toBeVisible();
    await expect(reception).toContainText('尚无观测');
    await expect(backup).not.toContainText('已关闭');
    expect(state.writes).toHaveLength(0);
  });
}

test('备份重试与原文冲突保留已确认时间，失联时不得继续报告已启用',async ({page}) => {
  const state = await setup(page);
  await page.setViewportSize({width:390,height:844});
  const now = Date.parse('2026-12-22T02:03:04Z');
  await page.clock.install({time:now});
  const backup = {state:'RETRYING',observedAtMillis:String(now),validUntilMillis:String(now+120000),
    committedAtMillis:String(now-30000)};
  state.observation = {formatVersion:1,source:{spaceId:'plant-a',sourceInstanceId:'kafka.lab.tempA'},backup};
  await login(page);
  const channel = page.locator('dl div').filter({hasText:'原始备份'});
  await expect(channel).toContainText('备份重试中');
  await expect(channel).toContainText('10:02:34');
  backup.state = 'CONFLICT';
  await button(page,'刷新来源').click();
  await expect(channel).toContainText('原文冲突 · 已停止');
  await expect(channel).toContainText('10:02:34');
  await capture(page,'conflict-390');
  state.observation = undefined;
  await button(page,'刷新来源').click();
  await expect(page.getByLabel('来源观测')).toContainText('已核对实例');
  await expect(channel).toContainText('观测中断 · 未知');
  await expect(channel).toContainText('10:03:04');
  await expect(channel).not.toContainText('已关闭');
});

test('授权列表移除原主题后，新来源连接失败不得显示原实例及观测',async ({page}) => {
  const state = await setup(page);
  const now = Date.now();
  state.observation = {
    formatVersion:1,source:{spaceId:'plant-a',sourceInstanceId:'kafka.lab.tempA'},
    reception:{state:'RECEIVING',observedAtMillis:String(now),validUntilMillis:String(now+60000)}
  };
  await login(page);
  await expect(page.getByLabel('来源观测')).toContainText('接收中');
  state.topics = ['backup'];
  state.disconnected = true;
  await button(page,'刷新来源').click();
  await expect(page.getByText(/Kafka 来源暂不可用/)).toBeVisible();
  await expect(input(page,'主题')).toHaveValue('backup');
  await expect(page.locator('body')).not.toContainText('kafka.lab.tempA');
  await expect(page.getByLabel('来源观测')).not.toContainText('最后观测');
});

for (const width of [1440,390]) {
  test('单点和多点原文就地核对，不上传本地输入 '+width,async ({page}) => {
    await page.setViewportSize({width,height:900});
    await setup(page);
    const writes = [];
    page.on('request',r=>{if (r.url().includes('/acquisition/') && r.method()==='POST') writes.push(r.url());});
    await login(page);
    await expect(page.getByText('kafka.lab.tempA')).toBeVisible();
    await button(page,'JSON 试解析').click();
    const trial = page.getByRole('region',{name:'JSON 试解析'});
    const editor = input(page,'样本 JSON');
    const apply = button(page,'将字段和修订套用到当前 Kafka 来源');
    await button(page,'单点 JSON').click();
    await expect(trial).toContainText('/value');
    await expect(trial).toContainText('0.40 MPa');
    await editor.fill((await editor.inputValue()).replace('inlet','outlet'));
    await button(page,'试解析').click();
    await expect(trial).toContainText('/point');
    await expect(apply).toBeDisabled();
    await button(page,'多点 JSON').click();
    await expect(trial).toContainText('0.50 MPa');
    const raw = (await editor.inputValue()).replace('0.50','0.40');
    await editor.fill(raw);
    await expect(apply).toBeDisabled();
    await button(page,'试解析').click();
    await expect(trial).toContainText('0.40 MPa');
    await expect(trial).toContainText('1.38 MPa');
    await editor.fill(raw.slice(0,-1));
    await button(page,'试解析').click();
    await expect(trial).toContainText('试解析失败');
    await expect(trial).toContainText('已过期');
    await expect(trial).toContainText('0.40 MPa');
    await expect(apply).toBeDisabled();
    await capture(page,'preview-multi-'+width);
    await button(page,'还原样本').click();
    await apply.click();
    await expect(input(page,'解析修订')).toHaveValue('4');
    await expect(button(page,'目录同步')).toBeDisabled();
    expect(writes).toEqual([]);
  });
}

test('异常采样只保留同实例、同分区、同声明的上次成功读数',async ({page}) => {
  const state = await setup(page);
  await login(page);
  await prepare(page);
  state.rows = [sample(1,'bad')];
  await input(page,'起始位置').fill('2');
  await button(page,'采样预览').click();
  const last = page.getByRole('region',{name:'上次成功采样'});
  await expect(last).toContainText('D2 · 分区 0 · 位置 1');
  await expect(button(page,'批量登记')).toHaveCount(0);
  await input(page,'分区').selectOption('1');
  await button(page,'采样预览').click();
  await expect(page.getByText(/分区 1 .*解析失败/)).toBeVisible();
  await expect(last).toHaveCount(0);
  expect(state.writes).toHaveLength(0);
});

test('授权来源、同名重建、读取迟到与声明变化均隔离旧预览',async ({page}) => {
  const state = await setup(page);
  state.denied = true;
  await login(page);
  await expect(page.getByRole('alert')).toContainText('无权');
  await expect(input(page,'授权连接')).toBeDisabled();
  state.denied = false;
  await button(page,'刷新来源').click();
  await prepare(page);
  await expect(page.locator('body')).not.toContainText('PRIVATE-CONNECTION');
  state.instance = 'tempB';
  await button(page,'刷新来源').click();
  await expect(page.getByText('kafka.lab.tempB')).toBeVisible();
  await expect(button(page,'批量登记')).toHaveCount(0);
  let release;
  state.paused = new Promise(resolve => { release = resolve; });
  const request = page.waitForRequest('**/acquisition/preview');
  await button(page,'采样预览').click();
  await request;
  await input(page,'主题').selectOption('backup');
  await expect(page.getByText('kafka.lab.archive')).toBeVisible();
  release();
  await expect(page.getByRole('region',{name:'报文解析'})).toHaveCount(0);
  await prepare(page);
  await input(page,'解析修订').fill('5');
  await expect(button(page,'批量登记')).toHaveCount(0);
  expect(state.writes).toHaveLength(0);
});

test('异常定位到 nde，拒绝无权写入，结果未知按原目录查证',async ({page}) => {
  const state = await setup(page);
  state.rows.push(sample(2,'42'));
  await login(page);
  await input(page,'采样条数').fill('4');
  await button(page,'采样预览').click();
  await expect(page.getByText(/位置 3 .*解析失败 .*properties\/nde/)).toBeVisible();
  await expect(button(page,'批量登记')).toHaveCount(0);
  await input(page,'采样条数').fill('3');
  await prepare(page);
  state.next = 503;
  await submit(page);
  await expect(button(page,'批量登记')).toBeDisabled();
  await button(page,'查证原批次').click();
  await expect(page.getByRole('status')).toContainText('目录已包含');
  expect(state.writes).toHaveLength(1);
  state.next = 403;
  await submit(page);
  await expect(page.getByRole('alert')).toContainText('无权');
  await expect(button(page,'批量登记')).toBeDisabled();
});

test('单批登记、重入、冲突与过时目标拒绝', async ({page}) => {
  const state = await setup(page);
  await login(page);
  await prepare(page);
  for (let n=1;n<=2;n++) {
    await submit(page);
    await expect(page.getByRole('status')).toContainText('已确认登记 2 台设备、4 个单值点');
    expect(state.writes).toHaveLength(n);
  }
  expect(state.writes[0]).toEqual(state.writes[1]);
  expect(state.writes[0].devices).toHaveLength(2);
  state.next = 409;
  await input(page,'D1 properties.de 采集点 ID').fill('other');
  await submit(page);
  await expect(page.getByRole('alert')).toContainText('cp1de');
  await button(page,'查看采集目录').click();
  await page.getByRole('button',{name:/cp1de/}).click();
  state.stale = true;
  await button(page,'进入绑定').click();
  await expect(page.getByRole('alert')).toContainText('无法核对');
  await expect(page.getByText('properties.de',{exact:true})).toHaveCount(0);
});

test('同名主题重建后按原修订查历史，绑定地址刷新后重新授权定位', async ({page}) => {
  const state = await setup(page);
  await login(page);
  await prepare(page);
  await submit(page);
  await expect(page.getByRole('status')).toContainText('已确认登记');
  state.instance = 'tempC';
  await button(page,'刷新来源').click();
  await expect(page.getByText('kafka.lab.tempC')).toBeVisible();
  await button(page,'查历史修订').click();
  await button(page,'查询目录').click();
  await expect(page.getByText('kafka.lab.tempA')).toBeVisible();
  await page.getByRole('button',{name:/cp1de/}).click();
  await button(page,'进入绑定').click();
  await expect(page.getByRole('heading',{name:/待绑定采集点 cp1de/})).toBeVisible();
  await page.reload();
  await expect(page.locator('body')).not.toContainText('cp1de');
  await page.locator('#credential').fill('U'.repeat(40));
  await button(page,'连接工作台').click();
  await expect(page.getByRole('heading',{name:/待绑定采集点 cp1de/})).toBeVisible();
  await button(page,'取消并返回目录').click();
  await expect(page.getByRole('button',{name:/cp1de/,pressed:true})).toBeVisible();
  expect(state.writes).toHaveLength(1);
});

for (const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]) {
  test('采集点预选与原位返回 ' + width + '×' + height,async ({page}) => {
    await page.setViewportSize({width,height});
    const state = await setup(page);
    await login(page);
    await prepare(page);
    if (width === 390) await page.evaluate(() => window.scrollTo(0,document.body.scrollHeight));
    await capture(page,'preview-' + width);
    await submit(page);
    await expect(page.getByRole('status')).toContainText('已确认登记');
    // 同一页内前置更多同名前缀的测试设备，确保列表有真实滚动距离。
    for (let i=10;i<=19;i++) {
      state.catalog.points.unshift(...['de','nde'].map(code => ({
        deviceId:'D'+i,fieldPath:'properties.'+code,acquisitionPointId:'cp'+i+code
      })));
    }
    await button(page,'查看采集目录').click();
    await input(page,'筛选采集点').fill('D1');
    const selected = page.getByRole('button',{name:/\bcp1de\b/});
    await selected.click();
    const scroll = () => page.getByRole('region',{name:'采集目录'}).locator('.object-results').evaluate(node => node.scrollTop);
    const offset = await scroll();
    expect(offset).toBeGreaterThan(0);
    await capture(page,'selected-' + width);
    await button(page,'进入绑定').click();
    const url = new URL(page.url());
    expect(Object.fromEntries(url.searchParams)).toEqual({
      view:'assets',space:'plant-a',source:'kafka.lab.tempA',stream:'pump-temperature',
      streamRevision:'1',parserRevision:'3',point:'cp1de'
    });
    await expect(page.getByRole('heading',{name:/待绑定采集点 cp1de/})).toBeVisible();
    await capture(page,'target-' + width);
    await button(page,'取消并返回目录').click();
    await expect(input(page,'筛选采集点')).toHaveValue('D1');
    await expect(selected).toHaveAttribute('aria-pressed','true');
    await expect.poll(scroll).toBe(offset);
    await capture(page,'returned-' + width);
    expect(state.writes).toHaveLength(1);
  });
}
