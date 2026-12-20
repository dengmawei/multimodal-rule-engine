import {chromium, expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {button, definitions, fromDirectory, group} from './asset-flow.mjs';

// 仅供独占的空资产库使用。由隔离环境经标准输入传入同时有目录读取和资产维护授权的临时身份。
const {number,space,token,source} = JSON.parse(readFileSync(0,'utf8'));
const browser = await chromium.launch({channel:'chrome',headless:true});
try {
  const page = await browser.newPage({viewport:{width:1366,height:768}});
  const root = 'http://127.0.0.1:'+number+'/?space='+space+'&view=';
  async function connect(target) {
    await page.goto(root+target);
    await page.locator('#credential').fill(token);
    await button(page,'连接工作台').click();
  }
  await connect('assets');
  await definitions(page);
  await page.setViewportSize({width:390,height:844});
  await connect('ingress&source='+source+'&stream=pump-temperature&streamRevision=1&parserRevision=3');
  await fromDirectory(page,1,'proxy');
  await fromDirectory(page,2);
  await connect('assets');
  await page.setViewportSize({width:1366,height:768});
  await group(page);
  await expect(page.locator('.detail')).toContainText('cp3de');
} finally {
  await browser.close();
}
