import {chromium, expect} from '@playwright/test';
import {readFileSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';

const {number, token, space, source, inactive, output, stage} = JSON.parse(readFileSync(0, 'utf8'));
const browser = await chromium.launch({channel:'chrome', headless:true});
try {
  const page = await browser.newPage({viewport:{width:1440,height:900}});
  const status = page.getByLabel('来源观测');
  const reception = status.locator('div').filter({hasText:'实时接收'});
  const backup = status.locator('div').filter({hasText:'原始备份'});
  const shot = name => page.screenshot({path:join(output,name+'.png'),animations:'disabled'});
  const response = () => page.waitForResponse(r => r.url().includes('/acquisition/source?'));
  await page.goto('http://127.0.0.1:'+number+'/?view=ingress&space='+space);
  await page.locator('#credential').fill(token);
  const first = response();
  await page.getByRole('button',{name:'连接工作台'}).click();
  const result = await first;
  expect(result.status()).toBe(200);
  const metadata = await result.json();
  expect(metadata.sourceInstanceId).toBe(source);
  const report = metadata.observation;
  expect(report.source).toEqual({spaceId:space,sourceInstanceId:source});
  await expect(status).toContainText('已核对实例');
  if (stage === 'unavailable') {
    expect(report.backup).toBeUndefined();
    await expect(backup).toContainText('未知');
  } else {
    expect(report.backup.state).toBe('ENABLED');
    await expect(backup).toContainText('已启用');
  }
  if (stage === 'initial') {
    expect(report.reception).toBeUndefined();
    await expect(reception).toContainText('未知');
    const next = response();
    await page.getByLabel('主题',{exact:true}).selectOption(inactive);
    const off = await (await next).json();
    expect(off.sourceInstanceId).not.toBe(source);
    expect(off.observation.source).toEqual({spaceId:space,sourceInstanceId:off.sourceInstanceId});
    expect(off.observation.backup.state).toBe('DISABLED');
    expect(off.observation.reception).toBeUndefined();
    await expect(backup).toContainText('已关闭');
    await shot('disabled');
    report.inactive = off.observation;
  } else {
    expect(report.reception.state).toBe('RECEIVING');
    if (stage !== 'unavailable') {
      await expect(backup).toContainText('最近确认提交');
      await expect(reception).toContainText(stage === 'stale' ? '停更 · 未知' : '接收中');
    }
    const time = new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',timeStyle:'medium',hour12:false});
    await expect(reception).toContainText(time.format(Number(report.reception.observedAtMillis)));
    await shot(stage);
  }
  writeFileSync(join(output,stage+'.json'),JSON.stringify(report));
} finally {
  await browser.close();
}
