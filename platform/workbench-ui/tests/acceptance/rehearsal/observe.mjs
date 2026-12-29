import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {chromium,expect} from '@playwright/test';
import {begin} from './exchange.mjs';

const {port,token,space,plan,traceFolder} = JSON.parse(readFileSync(0,'utf8'));
const origin = 'http://127.0.0.1:'+port;
const {graphId,graphRevision,operationId,planFingerprint,version} = plan;
const path = '/api/control/spaces/'+space;
const browser = await chromium.launch({channel:'chrome'});
try {
  const page = await browser.newPage({viewport:{width:1440,height:1000}});
  const errors = [], writes = [];
  page.on('pageerror',e=>errors.push(e.name));
  page.on('request',req=>{
    if (req.method()!=='GET' || new URL(req.url()).origin!==origin) writes.push(req.method());
  });
  const read = suffix => page.waitForResponse(r=>r.url()===origin+path+suffix,{timeout:95000});
  await page.goto(origin+'/?space='+space+'&view=run');
  await page.locator('#credential').fill(token);
  const [runs] = await Promise.all([read('/runs'),page.getByRole('button',{name:'连接工作台'}).click()]);
  assert.equal(runs.status(),200);
  const pageData = await runs.json();
  assert.equal(pageData.spaceId,space);
  const rows = pageData.items.filter(row=>row.operationId===operationId);
  assert.equal(rows.length,1);
  const [row] = rows;
  assert.deepEqual([row.graphId,row.graphRevision,row.planFingerprint,row.version,row.instance],
    [graphId,graphRevision,planFingerprint,version,'RUNNING']);

  // 主体只读查证原号，不能用重新发起发布或启动补齐缺失回执。
  await page.getByText('采样发布与启动查证',{exact:true}).click();
  const panel = page.getByRole('region',{name:'采样发布查证'});
  await panel.getByLabel('采样规则标识').fill(graphId);
  await panel.getByLabel('保存修订').fill(graphRevision);
  const receipts = [];
  for (const action of ['publish','start']) {
    await panel.getByLabel('原命令请求号（可选）').fill(action);
    const release = origin+'/api/workbench/spaces/'+space+'/graphs/'+graphId
      +'/revisions/'+graphRevision+'/scenario-publication';
    const probe=begin(traceFolder,'browser-plan-'+action,release,'GET');
    await page.route(release, async route=>route.continue({
      headers:{...await route.request().allHeaders(),...probe.headers}
    }),{times:1});
    // 原号回读只在修订获准后发出。先监听两者，避免拒绝被后续等待超时掩盖。
    const command='/point-rules/'+graphId+'/commands';
    const resource=origin+path+command;
    let lookup;
    await page.route(resource+'/'+action,async route=>{
      lookup=begin(traceFolder,'browser-original-'+action,resource,'GET',
        {requestId:action,action:action.toUpperCase(),graphId,graphRevision,planFingerprint});
      return route.continue({headers:{...await route.request().allHeaders(),...lookup.headers}});
    },{times:1});
    const original = read(command+'/'+action).catch(()=>null);
    const [candidate] = await Promise.all([page.waitForResponse(r=>r.url()===release,{timeout:95000}),
      panel.getByRole('button',{name:'核对采样修订'}).click()]);
    const approved = await candidate.json().catch(()=>null);
    probe.end(candidate.status(),approved);
    assert.equal(candidate.status(),200,'发布计划 '+candidate.status());
    assert.deepEqual(approved,{graphId,graphRevision,planFingerprint});
    const response = await original;
    assert.ok(response,'缺少原命令 '+action);
    const receipt = await response.json().catch(()=>null);
    lookup.end(response.status(),receipt);
    assert.equal(response.status(),200);
    assert.deepEqual([receipt.requestId,receipt.action,receipt.phase,receipt.planFingerprint,
      receipt.graphId,receipt.graphRevision,receipt.effectiveOperation],
      [action,action.toUpperCase(),'CONFIRMED',planFingerprint,graphId,graphRevision,
        action==='start' ? operationId : null]);
    await expect(panel).toContainText('原请求 '+action,{timeout:30000});
    await expect(panel).toContainText('实例版本 '+version);
    receipts.push(receipt);
  }
  await expect(panel).toContainText('启动实例 '+operationId);
  assert.deepEqual(errors,[]);
  assert.deepEqual(writes,[]);
  process.stdout.write(JSON.stringify({chrome:browser.version(),space,receipts,operationId,version}));
} finally {
  await browser.close();
}
