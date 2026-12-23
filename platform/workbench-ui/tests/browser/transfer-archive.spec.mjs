import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {randomUUID} from 'node:crypto';

// 历史快照只用于验证渲染。各帧独立进入，禁止借用当前会话或发出控制命令。
const archive = JSON.parse(await readFile(new URL('../../../docs/m1-review/transfer/results.json',import.meta.url)));
let server,origin;
test.beforeAll(async () => {
  server = await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await server.listen();
  origin = 'http://127.0.0.1:'+server.httpServer.address().port;
});
test.afterAll(async () => server?.close());

for (const stage of ['both','silent','inherited','unchanged']) {
  test('M1 归档只读回放 '+stage,async ({page}) => {
    const row = archive[stage], writes = [], errors = [];
    let sequence = 0;
    page.on('pageerror',e => errors.push(e.message));
    page.on('request',r => { if (r.method()!=='GET') writes.push(r.method()); });
    await page.route(origin+'/workbench-runtime.json',route =>
      route.fulfill({json:{pluginOrigin:'http://localhost:'+server.httpServer.address().port}}));
    await page.route(origin+'/api/**',route => {
      const path = new URL(route.request().url()).pathname;
      if (route.request().method()==='GET') {
        if (path==='/api/t05/spaces/plant/operator-access') return route.fulfill({json:{
          spaceId:'plant',actorId:'archive',manage:false,upload:false,graphWrite:false
        }});
        if (path==='/api/control/spaces/plant/runs') return route.fulfill({json:{
          spaceId:'plant',sequence:String(++sequence),observedAt:row.observedAt,fresh:true,items:[row]
        }});
      }
      return route.fulfill({status:403,json:{code:'FORBIDDEN'}});
    });
    await page.goto(origin+'/?space=plant&view=run');
    await page.locator('#credential').fill(randomUUID());
    await page.getByRole('button',{name:'连接工作台'}).click();
    await page.locator('button.obs-row:visible').click();
    const report = page.getByRole('region',{name:'版本交接'});
    await expect(report).toBeVisible();
    const first = report.locator('details').first();
    await first.locator('summary').click();
    await expect(first).toContainText('V3 · 代次 1 · 切点 3');
    const previous = archive.both.transfer.segments[0].deliveries[0];
    await expect(first).toContainText(previous.effectId);
    await expect(first).toContainText(previous.attemptId);
    await expect(first).toContainText(stage==='both'?'回执待确认':'已确认');
    if (stage==='silent') {
      await expect(report).toContainText('本版已提交 1 帧 · 下一位置 5');
      await expect(report).toContainText('回退版本 · V4 → V3');
    }
    if (stage==='inherited') {
      await expect(report).toContainText('本版已提交 0 帧 · 下一位置 5');
      const last = report.locator('details').last();
      await last.locator('summary').click();
      await expect(last).toContainText('V4 · 代次 5 · 切点 5');
      await expect(last).toContainText('本段无输出，已提交 1 帧');
    }
    if (stage==='unchanged') {
      await expect(report.getByRole('alert')).toContainText('P101 的测点绑定已变化');
      await expect(page.getByRole('button',{name:'切换版本',exact:true})).toHaveCount(0);
    }
    if (process.env.TRANSFER_ARCHIVE_OUTPUT) {
      await report.screenshot({path:join(process.env.TRANSFER_ARCHIVE_OUTPUT,stage+'.png')});
    }
    expect(errors).toEqual([]);
    expect(writes).toEqual([]);
  });
}
