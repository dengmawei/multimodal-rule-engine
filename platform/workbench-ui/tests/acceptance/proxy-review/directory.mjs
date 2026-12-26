import {chromium, expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';

// 凭据仅通过标准输入传给本轮浏览器。实际提交和读回均走管理源，不拦截请求。
const {port, mode, role, token, stream, output, pages, mappings, record} = JSON.parse(readFileSync(0, 'utf8'));
const {spaceId, sourceInstanceId, parserRevision} = stream.ref;
const targets = mappings ?? ['D001','D002','D003'].flatMap(id =>
  ['inlet','outlet'].map(code => [id,code,id+'-'+code]));
const browser = await chromium.launch({channel:'chrome'});
const viewport = {width:1366,height:768};
const page = await browser.newPage({viewport,recordVideo:record?{dir:output,size:viewport}:undefined});
try {
  const button = name => page.getByRole('button',{name,exact:true});
  const panel = page.getByRole('region',{name:'目录同步与一级映射'});
  const capture = step => page.screenshot({path:join(output, mode+'-'+step+'.png'),fullPage:true});
  const writes = [], errors = [], external = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('response', response => {
    const url = new URL(response.url());
    if (response.request().method() !== 'GET') writes.push([url.pathname,response.status()]);
    if (url.pathname.startsWith('/v1/')) external.push([url.search,response.status()]);
  });
  await page.goto('http://127.0.0.1:'+port+'/?view=ingress&space='+spaceId);
  await page.locator('#credential').fill(token);
  await button('连接工作台').click();
  await expect(page.getByText(sourceInstanceId,{exact:true})).toBeVisible({timeout:30000});
  if (stream.ref.streamId==='pump-pressure') {
    await button('JSON 试解析').click();
    await button(mode==='local'?'独立来源':'混合来源').click();
    await button('将字段和修订套用到当前 Kafka 来源').click();
  }
  await button('目录同步').click();
  await expect(button('导入文件')).toBeEnabled();
  await expect(panel).toContainText('流修订 1 解析修订 '+parserRevision);

  const load = (incomplete=false) => mode==='hybrid' ? button('同步外部目录').click() :
    page.getByLabel('目录文件').setInputFiles({name:'catalog.jsonl',mimeType:'application/json',
      buffer:Buffer.from(pages.slice(0,incomplete?1:3).map(row => JSON.stringify(row)).join('\n'))});
  if (role==='reader') {
    await load(true);
    await expect(page.getByRole('alert')).toContainText(mode==='local'?'断页':'暂不可用');
    await expect(button('核对一级映射')).toHaveCount(0);
    await expect(panel).not.toContainText('最近完整版本');
    await capture('interrupted');
  }

  await load();
  await expect(panel).toContainText('待映射 '+targets.length+' 点');
  await expect(panel).toContainText('最近完整版本 7');
  for (const [id,code,point] of targets) {
    await page.getByLabel(id+' '+code+' 采集点 ID',{exact:true}).fill(point);
  }
  await button('核对一级映射').click();
  await button('确认登记').click();
  if (role==='reader') {
    await expect(page.getByRole('alert')).toContainText('无权');
    await expect(panel).toContainText('本地已确认 0 点');
  } else {
    await expect(page.getByRole('status')).toContainText('一级映射已确认');
    await load();
    await expect(panel).toContainText('同版重读');
    await expect(panel).toContainText('本地已确认 '+targets.length+' 点');
    await expect(panel).toContainText('待映射 0 点');
    await expect(button('核对一级映射')).toHaveCount(0);
  }
  await capture(role);
  const first = ['?pageNumber=1',200], second = '?pageNumber=2&snapshotVersion=7';
  const complete = [first,[second,200],['?pageNumber=3&snapshotVersion=7',200]];
  expect(external).toEqual(mode==='local'?[]:role==='reader'?
    [first,[second,503],[second,503],...complete]:[...complete,...complete]);
  expect(writes).toEqual([['/api/control/spaces/'+spaceId+'/acquisition/registrations',role==='reader'?403:200]]);
  expect(errors).toEqual([]);
  console.log(JSON.stringify({chrome:browser.version(),role,external,writes}));
} finally {
  if (record) {
    await page.context().close();
    await page.video().saveAs(join(output,role+'.webm'));
    await page.video().delete();
  }
  await browser.close();
}
