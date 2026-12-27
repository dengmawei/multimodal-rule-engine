import {chromium,expect} from '@playwright/test';
import {startReview} from '../../acceptance/window-review.mjs';
import {fileURLToPath} from 'node:url';

// 在独立的临时端口补录观察时刻与查证后的证据。不会控制用户的评审标签页。
const {server,origin,requests,attemptPath}=await startReview();
const browser=await chromium.launch({channel:'chrome',headless:true});
try{
  const page=await browser.newPage({viewport:{width:390,height:760}});
  const capture=name=>page.screenshot({path:fileURLToPath(new URL(name+'.png',import.meta.url)),animations:'disabled'});
  await page.goto(origin);
  const open=page.getByRole('button',{name:'定位窗口节点'});
  await expect(open).toBeInViewport();
  await capture('mobile-home');
  await page.setViewportSize({width:1366,height:768});
  await open.click();
  const steps=page.getByRole('group',{name:'观察位置'}).getByRole('button');
  for(const [i,name] of ['timely','waiting'].entries()){
    await steps.nth(i).click();
    await expect(steps.nth(i)).toHaveAttribute('aria-pressed','true');
    await capture(name);
  }
  await page.getByRole('button',{name:'查看只读诊断'}).click();
  await page.getByRole('button',{name:/查证原尝试/}).click();
  await expect(page.locator('.window-evidence [role=status]')).toContainText('已确认');
  expect(requests.filter(request=>request.path===attemptPath)).toEqual([{path:attemptPath,method:'GET'}]);
  expect(requests.every(request=>request.method==='GET')).toBe(true);
  await capture('confirmed');
  console.log(browser.version(),requests);
}finally{
  await browser.close();
  await server.close();
}
