import {chromium,expect} from '@playwright/test';
import {startReview,sample,spaceId,templateId,token} from './scenario-review.mjs';

// 用构建产物复核直达、停用后的旧图编辑和重新登录。业务请求仍发往独占回环样本。
const state = sample();
const {server,origin} = await startReview(state);
let browser;
try {
  browser = await chromium.launch({channel:'chrome'});
  const page = await browser.newPage({viewport:{width:1366,height:768}});
  const button = name => page.getByRole('button',{name,exact:true});
  const login = async () => {
    await page.locator('#credential').fill(token);
    await button('连接工作台').click();
  };
  await page.route(origin+'**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path==='/factory/') return route.fulfill({path:'dist/index.html'});
    if (/^\/factory\/assets\/index-[\w-]+\.(css|js)$/.test(path))
      return route.fulfill({path:'dist'+path.slice('/factory'.length)});
    return route.continue();
  });
  await page.goto(origin+'?space='+spaceId+'&view=scenarios&scenario='+templateId+'&templateRevision=1');
  await login();
  await expect(page.getByLabel('模板修订')).toHaveValue('1');
  await page.getByLabel('独立规则名称').fill('停用前创建');
  await button('生成独立草稿').click();
  await button('打开独立草稿').click();

  state.phase = 'DISABLED';
  await button(templateId+' · 修订 1').click();
  await expect(page.getByText(/所有修订仅供查阅/)).toBeVisible();
  await expect(button('生成独立草稿')).toHaveCount(0);
  await button('编排画布').click();
  await page.getByLabel('规则名称',{exact:true}).fill('停用后编辑原图');
  await button('保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  await page.reload();
  await login();
  await expect(page.getByRole('heading',{name:'停用后编辑原图'})).toBeVisible();
  await expect(button(templateId+' · 修订 1')).toBeVisible();
  expect(state.posts).toHaveLength(1);
  expect(state.graphs.size).toBe(1);
  console.log('构建产物与内存样本通过。停用后重新登录仍能打开原图修订 1，模板来源 R1，创建一次。');
} finally {
  await browser?.close();
  await server.close();
}
