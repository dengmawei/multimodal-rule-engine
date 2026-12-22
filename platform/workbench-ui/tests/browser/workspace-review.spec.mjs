import {test,expect} from '@playwright/test';
import {startReview,sampleToken} from '../acceptance/workspace-review.mjs';

let review;
test.beforeAll(async()=>{review=await startReview();});
test.afterAll(async()=>review?.server.close());
const button=(page,name)=>page.getByRole('button',{name,exact:true});
async function capture(page,name){
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  if(process.env.REVIEW_EVIDENCE)await page.screenshot({
    path:process.env.REVIEW_EVIDENCE+'/'+name+'.png',fullPage:true,animations:'disabled'});
}

test('只读三页评审，采集点、候选缺绑与冻结运行版分别核对',async({page})=>{
  const writes=[],errors=[];
  page.on('pageerror',error=>errors.push(error.message));
  page.on('request',request=>{if(request.method()!=='GET')writes.push(request.method());});
  await page.setViewportSize({width:1440,height:900});
  for(const name of ['directory','asset','home']){
    await page.goto(review.url(name));
    await page.locator('#credential').fill(sampleToken);
    await button(page,'连接工作台').click();
    if(name==='directory'){
      await page.getByLabel('筛选采集点').fill('D1');
      await expect(page.locator('.object-choice')).toHaveCount(2);
      await expect(page.locator('.binding')).toContainText('cp1de');
    }else if(name==='asset'){
      await page.getByLabel('对比历史快照').selectOption('1');
      await expect(page.locator('.history')).toContainText('新增 P103');
      await expect(page.locator('.warning')).toContainText('缺绑 1 项');
    }else{
      await expect(page.locator('button.obs-row')).toHaveCount(4);
      await expect(page.locator('button.obs-row').first()).toContainText('运行版 V3');
    }
    await capture(page,name);
  }
  await page.locator('button.obs-row').first().click();
  await expect(page.locator('.obs-version')).toContainText('最新发布版 V4');
  await expect(page.locator('.location-bar')).toContainText('运行版 V3');
  await button(page,'返回').click();
  await expect(page).toHaveURL(review.url('home'));
  expect(writes).toEqual([]);
  expect(errors).toEqual([]);
});
