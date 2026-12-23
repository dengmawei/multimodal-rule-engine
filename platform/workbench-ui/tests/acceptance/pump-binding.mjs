import {chromium,expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {bindingReview} from './binding-review.mjs';
import {button} from './asset-flow.mjs';

const {number,token,space,source,workbook} = JSON.parse(readFileSync(0,'utf8'));
const browser = await chromium.launch({channel:'chrome',headless:true});
try {
  const page = await browser.newPage({viewport:{width:1440,height:900}});
  const root = 'http://127.0.0.1:'+number+'/?space='+space+'&view=';
  await page.goto(root+'ingress&source='+source+'&stream=pump-pressure&streamRevision=1&parserRevision=1');
  await page.locator('#credential').fill(token);
  await button(page,'连接工作台').click();
  await page.getByLabel('筛选采集点').fill('D061');
  await page.getByRole('button',{name:/D061.inlet/}).click();
  await button(page,'进入绑定').click();
  await page.getByRole('button',{name:/P061/}).click();
  await button(page,'绑定').click();
  await page.getByRole('checkbox').check();
  await button(page,'确认绑定').click();
  await expect(page.locator('.detail')).toContainText('D061.inlet');
  await button(page,'返回采集目录').click();
  await expect(page.getByLabel('筛选采集点')).toHaveValue('D061');
  await button(page,'业务资产').click();
  await button(page,'打开资产目录').click();
  const plans = [];
  page.on('response',response => {
    if (response.url().endsWith('/assets/bindings/preflight')) plans.push(response);
  });
  await bindingReview(page,workbook,'proxy');
  expect(plans).toHaveLength(2);
  for (const [i,response] of plans.entries()) {
    expect(response.status()).toBe(200);
    const rows = await response.json();
    expect(rows.map(r => r.line)).toEqual([2,3,4,5,6]);
    expect(rows.map(r => r.code)).toEqual(i ? ['UNCHANGED','UNCHANGED','UNCHANGED','ADD','ADD'] :
      ['ADD','ADD','ADD','ADD','ADD']);
    expect(rows.map(r => r.fieldPath)).toEqual(['properties.outlet','properties.inlet',
      'properties.outlet','properties.inlet','properties.outlet']);
  }
} finally {
  await browser.close();
}
