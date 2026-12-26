import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';

const [folder,step,api]=process.argv.slice(2);
const row=JSON.parse(await readFile(join(folder,step+'.json'),'utf8'));
const server=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
await server.listen();
const browser=await chromium.launch({channel:'chrome',headless:true});
try{
  const page=await browser.newPage({viewport:{width:1440,height:900}});
  const origin='http://127.0.0.1:'+server.httpServer.address().port;
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route(origin+'/',route=>route.fulfill({contentType:'text/html',body:
    '<!doctype html><html lang="zh"><meta charset="utf-8"><style>body{max-width:1200px;margin:auto;padding:24px;font:16px system-ui;background:#f6f8fa;color:#193746;--line:#aec6d0;--raised:white;--surface:white;--muted:#456174;--primary:#136f64}button{padding:8px;font:inherit;margin:4px}code{overflow-wrap:anywhere}</style><main></main></html>'}));
  await page.route(origin+'/api/**',async route=>{
    const request=route.request();
    const response=await route.fetch({url:api+new URL(request.url()).pathname,timeout:60000});
    if(step==='activate'&&request.method()==='POST')return route.abort();
    await route.fulfill({response});
  });
  await page.goto(origin);
  await page.evaluate(async row=>{
    const {mount}=await import('/tests/acceptance/sampling-transfer.js');
    await mount(row);
  },row);
  const report=page.getByRole('region',{name:'版本交接'});
  await expect(report.locator('.progress .line:not(.columns)')).toHaveCount(12);
  if(['unknown','rollback'].includes(step)){
    await expect(report).toContainText('53 · 仅更新状态');
    const old=report.locator('details').filter({hasText:'notify'}).filter({hasText:'切点 53'}).first();
    await old.locator('summary').click();
    await expect(old).toContainText('原尝试');
    if(step==='unknown'){
      await expect(report).toContainText('回退受限');
      await expect(page.getByRole('button',{name:'回退版本'})).toHaveCount(0);
    }else{
      await expect(report).toContainText('p0 从 54 开始');
      await expect(report).toContainText('p1 从 38 开始');
    }
  }
  await page.screenshot({path:join(folder,step+'.png'),fullPage:true});
  if(['activate','rollback'].includes(step)){
    const name=step==='activate'?'切换版本':'回退版本';
    const click=name=>page.getByRole('button',{name,exact:true}).click();
    await click(name);
    await click('核对并'+name);
    await click('确认提交');
    if(step==='activate')await click('查证原请求');
    await expect(page.getByRole('dialog')).toContainText('共 12 个分区',{timeout:45000});
    await page.screenshot({path:join(folder,step+'-confirmed.png')});
  }
  expect(errors).toEqual([]);
}finally{
  await browser.close();
  await server.close();
}
