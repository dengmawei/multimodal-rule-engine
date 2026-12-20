import {test, expect} from '@playwright/test';
import {createServer} from 'vite';

let server, url;
test.beforeAll(async () => {
  server = await createServer({server:{host:'127.0.0.1',port:0}});
  await server.listen();
  url = 'http://127.0.0.1:' + server.httpServer.address().port + '/tests/browser/fixtures/shared.html';
});
test.afterAll(async () => server?.close());

const points = Array.from({length:18}, (_,i) => ({
  id:'cp'+(18-i)+'de', revision:'9007199254740993', label:'驱动端温度', detail:'D'+(18-i)+' · properties.de'
}));
const button = (page, name) => page.getByRole('button',{name});
async function capture(page, info, name) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({path:info.outputPath(name+'.png'),fullPage:true});
}

test('列表分别呈现空目录、无匹配、拒绝和失败，重试与乱序响应互不覆盖', async ({page}, info) => {
  const late = Promise.withResolvers();
  let fail = true;
  await page.route('**/fixture/points?*', async route => {
    const query = new URL(route.request().url()).searchParams.get('query');
    if (query === '慢') await late.promise;
    if (query === '拒绝') return route.fulfill({status:403,json:{}});
    if (query === '重读' && fail) {
      fail = false;
      return route.fulfill({status:503,json:{}});
    }
    return route.fulfill({json:!query || query === '未登记' ? [] : [query === '慢' ? points[0] : points.at(-1)]});
  });
  await page.goto(url);
  const search = page.getByLabel('筛选采集点');
  for (const [query,expected,name] of [
    ['', '暂无可选对象', 'empty'], ['未登记', '没有匹配项', 'no-match'],
    ['拒绝','无权读取','denied'], ['重读','读取失败','failed']
  ]) {
    if (query) await search.fill(query);
    await expect(page.getByText(expected)).toBeVisible();
    await capture(page, info, name);
  }
  await button(page,'重试读取').click();
  await expect(button(page,/cp1de/)).toBeVisible();
  const started = page.waitForRequest(request => new URL(request.url()).searchParams.get('query') === '慢');
  await search.fill('慢');
  await started;
  await expect(page.getByText('正在读取…')).toBeVisible();
  await search.fill('新');
  await expect(button(page,/cp1de/)).toBeVisible();
  const finished = page.waitForResponse(response => new URL(response.url()).searchParams.get('query') === '慢');
  late.resolve();
  await (await finished).finished();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await expect(button(page,/cp18de/)).toHaveCount(0);
  await expect(button(page,/cp1de/)).toBeVisible();
});

test('切换会话代次清除筛选，旧请求迟到不能显示旧对象', async ({page}) => {
  const old = Promise.withResolvers();
  await page.route('**/fixture/points?*', async route => {
    const params = new URL(route.request().url()).searchParams;
    if (params.get('generation') === 'test-space/2') return route.fulfill({json:[points[0]]});
    if (params.get('query')) await old.promise;
    return route.fulfill({json:[points.at(-1)]});
  });
  await page.goto(url);
  const search = page.getByLabel('筛选采集点');
  const started = page.waitForRequest(request => new URL(request.url()).searchParams.get('query') === 'D1');
  await search.fill('D1');
  await started;
  await button(page,'切换空间').click();
  await expect(search).toHaveValue('');
  await expect(button(page,/cp18de/)).toBeVisible();
  const finished = page.waitForResponse(response => new URL(response.url()).searchParams.get('query') === 'D1');
  old.resolve();
  await (await finished).finished();
  await expect(button(page,/cp1de/)).toHaveCount(0);
});

test('取消返回发现修订已变化时不自动选中新版', async ({page}) => {
  let item = points.at(-1);
  await page.route('**/fixture/points?*',route => route.fulfill({json:[item]}));
  await page.goto(url);
  await button(page,/cp1de/).click();
  item = {...item, revision:'9007199254740994'};
  await button(page,'取消选择').click();
  const updated = button(page,/cp1de/);
  await expect(updated).toContainText(item.revision);
  await expect(updated).toHaveAttribute('aria-pressed','false');
  await expect(updated).not.toBeFocused();
});

test('上游同名字段用键盘选取，修订失效与非精确数值都保留原文', async ({page}, info) => {
  await page.setViewportSize({width:390,height:844});
  await page.goto(url+'?view=form');
  await expect(page.getByLabel('周期',{exact:true})).toBeDisabled();
  const picker = page.getByLabel('为温度字段选择上游字段');
  await picker.focus();
  await page.keyboard.press('End');
  const field = page.getByLabel('温度字段',{exact:true});
  await expect(field).toHaveValue('temp');
  await expect(page.getByText(/来源.*D2/)).toBeVisible();
  await button(page,'校验配置').click();
  await expect(page.getByRole('status')).toContainText('校验通过');
  await button(page,'更换 D2 修订').click();
  await expect(page.getByText('继承失效',{exact:true})).toBeVisible();
  await expect(field).toHaveValue('temp');
  await button(page,'校验配置').click();
  await expect(page.getByRole('status')).toContainText('继承失效');
  const coefficient = page.getByLabel('系数',{exact:true});
  await coefficient.fill('9007199254740993');
  await expect(coefficient).toHaveValue('9007199254740993');
  await expect(page.getByText(/可精确表示的数字/)).toBeVisible();
  await capture(page,info,'invalid');
  await field.fill('other');
  await coefficient.fill('0');
  await expect(page.getByText('继承失效',{exact:true})).toHaveCount(0);
  await button(page,'校验配置').click();
  await expect(page.getByRole('status')).toContainText('校验通过');
  await page.goto(url+'?view=form&readonly');
  await expect(field).toBeDisabled();
  await expect(picker).toBeDisabled();
});

test('先给根因再展开影响，未知观测可区分零值并定位', async ({page}, info) => {
  await page.setViewportSize({width:390, height:844});
  await page.goto(url+'?view=monitor');
  await expect(page.getByText('正常',{exact:true})).toBeVisible();
  await expect(page.getByText('MISSING_BINDING')).toBeVisible();
  await expect(page.getByText('PLAN_BLOCKED')).toBeHidden();
  await button(page,'切换观测状态').click();
  await expect(page.getByText('状态未知')).toBeVisible();
  await expect(page.getByText('正常',{exact:true})).toHaveCount(0);
  await expect(page.getByText(/已确认帧\s+0\s+最近观测\s+未提供/)).toBeVisible();
  await page.getByText('其他影响').click();
  await expect(page.getByText('PLAN_BLOCKED')).toBeVisible();
  await button(page,'定位机组').click();
  await expect(page.getByRole('status')).toHaveText('已定位到 G1');
  await capture(page,info,'diagnostics');
});

for (const [width,height] of [[1920,1080],[1440,900],[1366,768],[1024,768],[390,844]]) {
  test('采集点与资产选择往返、修订差异、确认查证 '+width+'×'+height, async ({page,browser}, info) => {
    await page.setViewportSize({width,height});
    const requests = [];
    const late = Promise.withResolvers();
    await page.route('**/fixture/points?*', route => route.fulfill({json:points}));
    await page.route('**/fixture/commands/*', async route => {
      const request = route.request();
      const requestId = request.url().split('/').at(-1);
      requests.push({method:request.method(),requestId,body:request.postDataJSON()});
      if (request.method() === 'POST') await late.promise;
      await route.fulfill({json:{requestId,phase:request.method()==='POST'?'REJECTED':'CONFIRMED'}});
    });
    await page.goto(url+'?timeout=400');
    const search = page.getByLabel('筛选采集点');
    await search.fill('驱动端');
    const point = button(page,/cp1de/);
    await point.scrollIntoViewIfNeeded();
    const scrollTop = () => page.locator('.object-results').evaluate(el => el.scrollTop);
    const before = await scrollTop();
    expect(before).toBeGreaterThan(0);
    await point.click();
    await expect(page.getByText(/D1 .*properties.de.*cp1de.*9007199254740993/)).toBeVisible();
    await expect(button(page,/P102/)).toBeDisabled();
    await expect(page.getByRole('table')).toContainText('P103');
    await capture(page,info,'asset-'+width);
    await button(page,'取消选择').click();
    await expect(search).toHaveValue('驱动端');
    await expect(point).toBeFocused();
    await expect(point).toHaveAttribute('aria-pressed','true');
    expect(await scrollTop()).toBe(before);
    await capture(page,info,'return-'+width);
    await point.press('Enter');
    await page.getByLabel('筛选资产').fill('P101');
    await button(page,/P101/).click();
    await button(page,'绑定采集点').click();
    await page.keyboard.press('Escape');
    expect(requests).toHaveLength(0);
    await button(page,'绑定采集点').click();
    const dialog = page.getByRole('dialog');
    await dialog.getByRole('button',{name:'确认提交'}).evaluate(element => {element.click();element.click();});
    await dialog.getByRole('button',{name:'关闭'}).click();
    await button(page,/结果待核实/).click();
    await expect(dialog).toContainText('bind-1001');
    await capture(page,info,'unknown-'+width);
    await button(page,'查证原请求').click();
    await expect(dialog).toContainText('已确认');
    const finished = page.waitForResponse(response => response.request().method()==='POST');
    late.resolve();
    await (await finished).finished();
    await expect(dialog).toContainText('已确认');
    expect(requests).toEqual([
      {method:'POST',requestId:'bind-1001',body:{
        point:{id:'cp1de',revision:'9007199254740993'},asset:{id:'P101',revision:'7'}
      }},
      {method:'GET',requestId:'bind-1001',body:null}
    ]);
    await dialog.getByRole('button',{name:'关闭'}).click();
    await button(page,'返回采集目录').click();
    await expect(point).toBeFocused();
    expect(await scrollTop()).toBe(before);
    console.log(JSON.stringify({width,height,chrome:browser.version(),before,after:await scrollTop(),requests}));
  });
}

test('明确拒绝时保留原因，不提示已完成或再次提交', async ({page}) => {
  await page.route('**/fixture/points?*', route => route.fulfill({json:points}));
  await page.route('**/fixture/commands/*', route => route.fulfill({json:{
    requestId:'bind-1001', phase:'REJECTED', message:'当前账户无权绑定此测点'
  }}));
  await page.goto(url);
  await button(page,/cp1de/).click();
  await button(page,/P101/).click();
  await button(page,'绑定采集点').click();
  await button(page,'确认提交').click();
  await expect(page.getByRole('status')).toContainText('已拒绝');
  await expect(page.getByRole('status')).toContainText('当前账户无权绑定此测点');
  await expect(button(page,'查证原请求')).toHaveCount(0);
  await expect(button(page,'确认提交')).toHaveCount(0);
});
