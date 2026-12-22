import {chromium, expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';

const {number, token, mode, stream, output} = JSON.parse(readFileSync(0, 'utf8'));
const browser = await chromium.launch({channel:'chrome',headless:true});
try {
  const page = await browser.newPage({viewport:{width:1440,height:900}});
  const button = name => page.getByRole('button',{name,exact:true});
  const label = name => page.getByLabel(name,{exact:true});
  const writes = [];
  page.on('request', r => { if (r.url().endsWith('/registrations')) writes.push(r.method()); });
  await page.goto('http://127.0.0.1:' + number + '/?view=ingress&space=' + stream.ref.spaceId);
  await page.locator('#credential').fill(token);
  await button('连接工作台').click();
  await expect(page.getByText(stream.ref.sourceInstanceId,{exact:true})).toBeVisible({timeout:30000});
  await button('JSON 试解析').click();
  await button(mode==='local'?'独立来源':'混合来源').click();
  await button('将字段和修订套用到当前 Kafka 来源').click();
  await label('采样条数').fill('1');
  const inlet = mode==='local'?'0.40':'0.50';
  for (const position of ['0','1']) {
    await label('起始位置').fill(position);
    const result = page.waitForResponse(r => r.url().endsWith('/acquisition/preview'));
    await button('采样预览').click();
    const response = await result;
    expect(response.status()).toBe(200);
    const data = await response.json();
    expect(data.stream).toEqual(stream);
    const [row] = data.samples;
    expect([row.partition,row.position,row.readings.length]).toEqual([0,position,position==='0'?2:0]);
    if (position==='0') {
      await expect(page.getByRole('cell',{name:inlet,exact:true})).toBeVisible();
      await expect(page.getByRole('cell',{name:mode==='local'?'1.10':'1.38',exact:true})).toBeVisible();
    } else {
      expect(row.pointer).toBeTruthy();
      await expect(page.getByText(/位置 1 .*有效的 JSON/)).toBeVisible();
      await expect(page.getByRole('region',{name:'上次成功采样'})).toContainText(inlet);
      await expect(button('批量登记')).toHaveCount(0);
    }
    await page.screenshot({path:join(output,mode+'-'+position+'.png'),fullPage:true});
    console.log(JSON.stringify({mode,instance:stream.ref.sourceInstanceId,position,readings:row.readings.length,
      pointer:row.pointer,chrome:browser.version()}));
  }
  expect(writes).toEqual([]);
} finally {
  await browser.close();
}
