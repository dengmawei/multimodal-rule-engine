import {test,expect} from '@playwright/test';
import {startReview} from '../acceptance/window-review.mjs';
import {message,oracle,index} from '../fixtures/window-sources.mjs';

const button=(page,name)=>page.getByRole('button',{name,exact:true});
const evidence=process.env.WINDOW_EVIDENCE;
const expected=oracle();
const held=expected.filter(r=>r.object==='U01'&&r.metric==='held');
const steps=held.filter(r=>index.trialEvidence.outputs.includes(r.result.split('-')[0]+'-'+r.at));
const sample=message(index.pages.home).data.context;
let review;
test.beforeAll(async()=>{review=await startReview();});
test.afterAll(async()=>{await review?.server.close();});
test.use({viewport:{width:1366,height:768}});
test.beforeEach(()=>{review.requests.length=0;});

async function screen(page,section,action,name){
  await expect(section).toContainText(sample.objectId);
  await expect(section).toContainText('修订 '+sample.graph.graphRevision);
  await expect(section).toContainText('事件 '+sample.eventId);
  await expect(section).toContainText('[0, 10) 秒');
  await expect(section.locator('h2').first()).toBeInViewport();
  await expect(button(page,action)).toBeInViewport({ratio:0.98});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  if(evidence&&name)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}
for(const theme of ['mixed','light','dark'])test('三页首屏、原节点、键盘和主题 '+theme,async({page})=>{
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.addInitScript(theme=>localStorage.setItem('gewu.theme',theme),theme);
  await page.goto(review.origin);
  await expect(page.locator('.workbench-nav [title]')).toHaveCount(6);
  const home=page.locator('.window-impact'),main=page.locator('.window-evidence');
  await expect(home.getByText(/目标 B 回执未知/)).toBeInViewport();
  await screen(page,home,'定位窗口节点',theme+'-home');
  await button(page,'定位窗口节点').focus();
  await page.keyboard.press('Enter');
  const selected=main.locator('.graph-node-selected');
  await expect(selected).toHaveAttribute('data-node-id',sample.nodeId);
  await expect(selected.locator('button')).toBeFocused();
  await expect(main.locator('.graph-node')).toHaveCount(3);
  await expect(main.locator('.graph-surface')).toHaveCSS('background-color',
    theme==='light'?'rgb(238, 244, 250)':'rgb(10, 27, 44)');
  await expect(main).toContainText('前值有效 15 秒');
  await expect(main).toContainText('覆盖 ≥ 100%');
  const positions=main.getByRole('group',{name:'观察位置'}).getByRole('button');
  await expect(positions).toHaveCount(steps.length);
  await expect(positions.last()).toBeInViewport();
  await screen(page,main,'查看只读诊断',theme+'-window');
  for(const [i,row] of steps.entries()){
    await positions.nth(i).click();
    const value=row.status==='WAIT'?'等待可信进度':Number(row.value)+' '+row.unit;
    await expect(main.locator('.window-result h3')).toContainText(value);
  }
  await positions.nth(1).click();
  await button(page,'查看只读诊断').click();
  const lookup=button(page,'查证原尝试 B-1');
  await expect(lookup).toBeInViewport({ratio:0.98});
  await expect(main).toContainText('计算已提交');
  await expect(main).toContainText('已确认 1 / 2，仍有回执待核实');
  await screen(page,main,'返回原窗口节点',theme+'-diagnostic');
  await lookup.dblclick();
  await expect(main.getByRole('status')).toContainText('第 14 秒 · 发送 1 次');
  expect(review.requests.filter(r=>r.path===review.attemptPath)).toHaveLength(1);
  expect(review.requests.every(r=>r.method==='GET')).toBeTruthy();
  await button(page,'返回原窗口节点').click();
  await expect(selected).toHaveAttribute('data-node-id',sample.nodeId);
  await expect(positions.nth(1)).toHaveAttribute('aria-pressed','true');
  await expect(main.locator('.window-result h3')).toContainText('等待可信进度');
  await expect(page).toHaveURL(/\?space=demo&view=window&graph=temperature&revision=8&node=window$/);
  expect(await page.evaluate(()=>Object.keys(history.state).sort())).toEqual(['depth','visit']);
  expect(errors).toEqual([]);
});
test('窄屏保留返回、滚动、首页筛选与固定事件，直达两个子页',async({page})=>{
  await page.setViewportSize({width:390,height:760});
  await page.goto(review.origin+'#window');
  const main=page.locator('.window-evidence');
  await screen(page,main,'查看只读诊断','mobile-window');
  await page.goBack();
  await button(page,'我的收藏').click();
  await button(page,'定位窗口节点').click();
  await expect(main).toBeVisible();
  await main.locator('.window-result summary').click();
  await page.evaluate(()=>window.scrollTo(0,110));
  const y=await page.evaluate(()=>scrollY);
  expect(y).toBeGreaterThan(0);
  await button(page,'查看只读诊断').click();
  await screen(page,main,'返回原窗口节点','mobile-diagnostic');
  const newer=message('home');
  newer.data.context.eventId='later';
  await page.evaluate(detail=>window.dispatchEvent(new CustomEvent('review-alert',{detail})),newer);
  await expect(main).toContainText('事件 t5');
  await expect(main).not.toContainText('later');
  await page.route('**/runs/alerts',r=>r.fulfill({json:newer}));
  await button(page,'返回原窗口节点').click();
  await expect(main).toContainText('事件 t5');
  await expect.poll(()=>page.evaluate(()=>scrollY)).toBe(y);
  await expect(main.locator('.window-result details')).toHaveJSProperty('open',true);
  await page.goBack();
  await expect(button(page,'我的收藏')).toHaveAttribute('aria-pressed','true');
  await expect(page.locator('.window-impact')).toContainText('事件 later');
  await page.unroute('**/runs/alerts');
  await page.goto(review.origin+'#diagnostic');
  await expect(button(page,'查证原尝试 B-1')).toBeVisible();
});
test('返回时缺少原观察位置不能退回最新帧',async({page})=>{
  await page.goto(review.origin+'#window');
  await page.getByRole('group',{name:'观察位置'}).getByRole('button').nth(1).click();
  await button(page,'查看只读诊断').click();
  await page.route('**/review-history.json',route=>route.fulfill({json:[message('complete-13')]}));
  await button(page,'返回原窗口节点').click();
  await expect(page.getByText(/找不到原观察时刻/)).toBeVisible();
  await expect(page.locator('.window-result')).toHaveCount(0);
});
test('固定时收到撤权即清除，后退不能复活原事件',async({page})=>{
  await page.goto(review.origin+'#diagnostic');
  await expect(button(page,'查证原尝试 B-1')).toBeVisible();
  await page.evaluate(detail=>window.dispatchEvent(new CustomEvent('review-alert',{detail})),
    message('errors/access_denied'));
  await expect(page.getByText(/无权访问原事件/)).toBeVisible();
  await page.goBack();
  await expect(page.getByText(/原事件已失效/)).toBeVisible();
  await expect(page.getByText(/U01/)).toHaveCount(0);
});
test('只读原尝试，断网与迟到响应不触发重发',async({page,context})=>{
  await page.goto(review.origin+'#diagnostic');
  const lookup=button(page,'查证原尝试 B-1');
  await expect(lookup).toBeVisible();
  await context.setOffline(true);
  await lookup.click();
  await expect(page.getByText(/查证未完成/)).toBeVisible();
  await context.setOffline(false);
  const late=Promise.withResolvers();
  await page.route('**/attempts/*',async route=>{
    await late.promise;
    await route.fulfill({json:message('attempt-confirmed')}).catch(()=>{});
  });
  await lookup.click();
  await expect(button(page,'查证中…')).toBeDisabled();
  await page.goBack();
  await expect(page.locator('.graph-node-selected')).toBeVisible();
  late.resolve();
  await page.goForward();
  await expect(lookup).toBeVisible();
  await expect(page.getByText(/查证结果/)).toHaveCount(0);
  expect(review.requests.every(r=>r.method==='GET')).toBeTruthy();
});
test('返回重验修订，拒绝清空后退内容，地址不能恢复权限',async({page})=>{
  await page.goto(review.origin+'#diagnostic');
  const lookup=button(page,'查证原尝试 B-1');
  await expect(lookup).toBeVisible();
  const stale=message('window');
  stale.data.graph.graphRevision='9';
  await page.route('**/revisions/8',r=>r.fulfill({json:stale}),{times:1});
  await page.goBack();
  await expect(page.getByText(/未切换到最新草稿/)).toBeVisible();
  await expect(page.locator('.graph-node')).toHaveCount(0);
  await page.goForward();
  await page.route('**/attempts/*',r=>r.fulfill({status:403,json:message('errors/access_denied')}));
  await lookup.click();
  await expect(page.getByText(/无权访问原事件/)).toBeVisible();
  await page.goBack();
  await expect(page.getByText(/原事件已失效/)).toBeVisible();
  await expect(page.getByText(/U01/)).toHaveCount(0);
  await page.reload();
  await expect(page.getByText(/原事件已失效/)).toBeVisible();
  await expect(page.locator('.graph-node')).toHaveCount(0);
});
test('切空间及退出后退无法回看受限内容',async({page})=>{
  await page.goto(review.origin+'#diagnostic');
  await expect(button(page,'查证原尝试 B-1')).toBeVisible();
  await button(page,'切换空间').click();
  await page.getByLabel('目标空间 ID').fill('another');
  await button(page,'确认切换').click();
  await expect(page).toHaveURL(/space=another/);
  await page.goBack();
  await expect(page.locator('.window-evidence')).toHaveCount(0);
  await expect(page.getByText(/U01/)).toHaveCount(0);
  await button(page,'退出工作台').click();
  await page.goBack();
  await expect(page.locator('#credential')).toHaveValue('');
  await expect(page.getByText(/U01/)).toHaveCount(0);
});

test('同窗多次观察仅追加原时刻，精确入口仍有歧义则撤下原窗',async({page})=>{
  const paths=[];
  await page.route('**/windows/0/COMPLETE**',route=>{
    const path=new URL(route.request().url()).pathname;
    paths.push(path);
    if (path===review.eventPath+'/at/'+sample.observedAtMillis&&paths.length===2)
      return route.fulfill({json:message(index.pages.diagnostic)});
    return route.fulfill({status:409,json:{code:'AMBIGUOUS'}});
  });
  await page.goto(review.origin+'#window');
  await button(page,'查看只读诊断').click();
  await expect(page.getByText(/未切换到最新草稿/)).toBeVisible();
  await expect(button(page,'查证原尝试 B-1')).toHaveCount(0);
  const pair=[review.eventPath,review.eventPath+'/at/'+sample.observedAtMillis];
  expect(paths).toEqual([...pair,...pair]);
});
