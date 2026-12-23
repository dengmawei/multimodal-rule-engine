import {chromium,expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {button,capture} from './asset-flow.mjs';

const {number,token,viewer,space} = JSON.parse(readFileSync(0,'utf8'));
const root = 'http://127.0.0.1:'+number;
const base = root+'/api/control/spaces/'+space+'/assets';
const browser = await chromium.launch({channel:'chrome',headless:true});
const desktop = {width:1440,height:900}, mobile = {width:390,height:844};
const errors = [];
async function connect(credential,view) {
  const page = await browser.newPage({viewport:desktop});
  page.setDefaultTimeout(10000);
  page.on('pageerror',e => errors.push(e.name));
  page.on('response',r => {
    if (r.status()===403 && r.request().method()==='GET' &&
        new URL(r.url()).pathname==='/api/control/spaces/'+space+'/runs') return;
    if (r.status()>=400 && !(r.url()===base+'/relations/apply' && r.status()===409))
      errors.push(new URL(r.url()).pathname+' '+r.status());
  });
  await page.goto(root+'/?space='+space+'&view='+view);
  await page.locator('#credential').fill(credential);
  await button(page,'连接工作台').click();
  return page;
}
try {
  const page = await connect(token,'home');
  const box = page.getByRole('dialog');
  const click = name => button(page,name).click();
  const field = name => box.getByLabel(name,{exact:true});
  const choose = id => page.locator('.object-choice').filter({hasText:id}).click();
  const select = id => box.locator('nav button').filter({hasText:id}).first().click();
  const preview = async(kind,role,target) => {
    await field('关系类型').selectOption(kind);
    await field('角色').fill(role);
    await field('目标').selectOption(target);
    await click('预检关系');
    await expect(box.locator('.plan')).toContainText(target);
  };
  const home = page.getByRole('button',{name:/查看业务资产/});
  await expect(home).toBeVisible();
  await expect(page.getByText('没有运行观测权限。',{exact:true})).toBeVisible();
  await capture(page,'home');
  await page.setViewportSize(mobile);
  await capture(page,'home-mobile');
  await home.click();
  await choose('P061');
  await expect(page.locator('.detail')).toContainText('D061.outlet');
  await capture(page,'asset-mobile');
  await page.setViewportSize(desktop);
  await click('模板');
  await choose('pump');
  await click('发布模板新版');
  await box.getByRole('checkbox').uncheck();
  await click('添加静态属性');
  await field('属性 ID').fill('ratedPower');
  await field('属性单位').fill('kW');
  await click('添加模板测点');
  for (const [key,value] of Object.entries({'测点 ID':'pump.speed','测点名称':'转速','点码':'speed','单位':'rpm'}))
    await field(key).fill(value);
  await click('确认发布新版');
  await expect(page.locator('.asset-panel>.notice')).toContainText('修订 2');
  await click('实例');
  await choose('P061');
  await click('资产树');
  await click('预检升级');
  for (const id of ['P061.speed','P061.inlet','P061.outlet','ratedPower','U01'])
    await expect(box.locator('.plan')).toContainText(id);
  await capture(page,'upgrade');
  await click('确认升级');
  await expect(box).toContainText('已回读确认 · 实例 R4');
  await field('ratedPower').fill('75');
  await click('确认全部属性');
  await expect(box).toContainText('已回读确认 · 实例 R5');
  await capture(page,'rating');
  await preview('PART','standby','P063');
  await click('确认关系');
  await expect(box).toContainText('关系已回读确认');
  await expect(box).toContainText('P063 R3');
  await capture(page,'instance');
  await select('U01');
  await preview('TREE','unit','GA');

  // 第二个请求在预检后推进目录修订，首次确认必须被锁内复查拒绝。
  const headers = {Authorization:'Bearer '+token};
  const directory = await (await page.request.get(base,{headers})).json();
  const parallel = await page.request.post(base+'/relations/apply',{headers,data:{
    expectedRevision:directory.directoryRevision,kind:'PRODUCTION',parent:'P061',role:'feeds',target:'P064',active:true}});
  expect(parallel.status()).toBe(200);
  const rejected = page.waitForResponse(r => r.url()===base+'/relations/apply');
  await click('确认关系');
  expect((await rejected).status()).toBe(409);
  await expect(page.locator('.asset-panel>.error')).toContainText('修订已过时');
  await capture(page,'conflict');
  await click('刷新资产');
  await click('资产树');
  await select('U01');
  await preview('TREE','unit','GA');
  await click('确认关系');
  await expect(box).toContainText('关系已回读确认');
  await expect(box.locator('dd')).toHaveText(['1 台','2 台','3 台']);
  await capture(page,'scope');
  await page.setViewportSize(mobile);
  await expect.poll(() => box.evaluate(el => el.scrollWidth<=el.clientWidth)).toBe(true);
  await capture(page,'scope-mobile');
  await page.setViewportSize(desktop);
  await preview('GROUP_POINT','meter','P064');
  await click('确认关系');
  await expect(box).toContainText('P064 R1');
  await expect(box).toContainText('P064.inlet');
  await box.locator('.edge').filter({hasText:'meter'}).getByRole('button',{name:'预检移除'}).click();
  await expect(box.locator('.plan')).toContainText('移除组级测点');
  await click('确认关系');
  await expect(box).not.toContainText('P064.inlet');
  await expect(box.locator('dd')).toHaveText(['1 台','2 台','3 台']);
  await click('U01 统计样例');
  await expect(box.locator('dd')).toHaveText(['70%','72.5%','65.37%']);
  await capture(page,'weights-sample');
  await click('关闭');
  await click('首页');
  await expect(home).toBeVisible();
  await home.click();
  await choose('P061');
  await expect(page.locator('.detail')).toContainText('禁止扩展');
  await expect(button(page,'扩展业务点')).toHaveCount(0);
  await expect(page.locator('.detail')).toContainText('D061.inlet');
  await capture(page,'revisit');

  const readonly = await connect(viewer,'assets&asset=P061');
  await expect(readonly.locator('.detail')).toContainText('当前授权仅可查看');
  await expect(button(readonly,'业务绑定 Excel')).toHaveCount(0);
  await button(readonly,'资产树').click();
  const view = readonly.getByRole('dialog');
  await expect(view.getByLabel('ratedPower')).toHaveValue('75');
  await expect(view.getByLabel('ratedPower')).toHaveJSProperty('readOnly',true);
  await expect(button(view,'确认全部属性')).toHaveCount(0);
  await expect(button(view,'预检关系')).toHaveCount(0);
  await expect(view).toContainText('P063 R3');
  expect(errors).toEqual([]);
} finally {
  await browser.close();
}
