import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {readFile} from 'node:fs/promises';
import assert from 'node:assert/strict';

// 目录与登录使用固定投影。图、计划、请求和执行结果由同轮试算或发布联验提供。
const release=process.env.PRESSURE_RELEASE_FOLDER;
const folder=release?release+'/':'../workbench-service/target/';
const {graphJson,plan,request,receipt}=release
  ? {...JSON.parse(await readFile(folder+'form-plan.json')),request:JSON.parse(await readFile(folder+'request.json'))}
  : JSON.parse(await readFile(folder+'browser-trial.json'));
const {nodes}=JSON.parse(graphJson);
const graphId=receipt?.graphId??'pressure',revision=request.base.graphRevision,title=release?'P101 与 P102 泵压差':'P101 泵压差';
const analysis={status:'VALID',plan,diagnostics:[],nodes:nodes.map(n=>({...n,
  validationAttempt:'checked',ports:[],normalizedConfigJson:n.configJson}))};
const api=new URL(process.env.TRIAL_ENDPOINT);
assert.equal(api.hostname,'127.0.0.1');
const vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
await vite.listen();
const origin='http://localhost:'+vite.httpServer.address().port;
const browser=await chromium.launch({channel:'chrome',headless:true});
try{
  const page=await browser.newPage({viewport:{width:1440,height:release?1900:1040}});
  const errors=[],writes=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',async route=>{
    const req=route.request(),path=new URL(req.url()).pathname;
    const send=json=>route.fulfill({json});
    if(req.method()!=='GET')writes.push(req.method()+' '+path);
    if(path.endsWith('/operator-access'))return send({actorId:'writer',spaceId:'plant',upload:false,manage:false,graphWrite:true});
    if(path.endsWith('/catalog'))return send({items:[],nextAfter:null});
    if(path.endsWith('/graph-directory'))return send({items:[{graphId,title,revision,analysisState:'VALID'}],nextAfter:null});
    if(path.endsWith('/graphs/'+graphId))return send({graphId,revision,title,graphJson,editorStateJson:'{}',analysis});
    if(path.endsWith('/sampling-trial')){
      const response=await fetch(api,{method:'POST',body:req.postData(),redirect:'error'});
      assert.equal(response.status,200);
      return send(await response.json());
    }
    return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
  });
  const click=name=>page.getByRole('button',{name,exact:true}).click();
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill('T'.repeat(40));
  await click('连接工作台');
  await click('规则编排');
  await page.locator('.rule-row').click();
  await click('采样隔离试算');
  const dialog=page.getByRole('dialog'),input=dialog.getByLabel('试算请求 JSON');
  const report=dialog.getByRole('region',{name:'隔离报告'});
  assert.deepEqual(JSON.parse(await input.inputValue()).base,request.base);
  await input.fill(JSON.stringify({...request,base:request.candidate}));
  await click('开始试算');
  await expect(dialog.getByRole('alert')).toContainText('修订或计划指纹');
  async function run(data,text){
    if(!await input.isVisible())await dialog.getByText('样本与预期',{exact:true}).click();
    await input.fill(JSON.stringify(data));
    await expect(report).toHaveCount(0);
    await click('开始试算');
    await expect(report.getByRole('status')).toContainText(text,{timeout:25000});
  }
  if(release){
    await run(request,'窗口内观察有差异');
    await expect(report.locator('h3')).toHaveText(['R1 · 样本断言通过','R2 · 预期不符']);
    await expect(report.locator('article').first().locator('tbody td:nth-child(4) span'))
      .toHaveText(['3','3','3','3','2','2']);
    await dialog.screenshot({path:folder+'trial.png'});
    assert.deepEqual(writes,['POST /api/workbench/spaces/plant/graphs/'+graphId+'/sampling-trial']);
  }else{
    await run({...request,captureLimit:12},'对比证据不足');
    await expect(report).toContainText('明细已截断');
    await expect(report).not.toContainText('样本断言通过');
    await run(request,'窗口内观察有差异');
    await expect(report.locator('h3')).toHaveText(['R1 · 样本断言通过','R2 · 预期不符']);
    await expect(report.locator('article').first().locator('tbody td:nth-child(4) span')).toHaveText(['5','4','2','5']);
    await expect(report.locator('article').last().locator('tbody tr').first().locator('small'))
      .toHaveText(['0.65 · 0.8 · 0.75 · 0.75 · 0.85','0.875 · 0.95 · 0.975 · 0.975 · 1.075']);
    await dialog.screenshot({path:folder+'browser-comparison.png'});
    await run({...request,candidate:null,selectedNodeId:'calc',expectations:[{nodeId:'calc',objectId:'P101',
      port:'row',field:'dp',expectedOccurrences:5,expectedValues:[.65,.80,.75,.75,.85]}]},'仅到 calc');
    await expect(report).toContainText('3 个节点');
    await expect(report).toContainText('样本断言通过');
    await dialog.screenshot({path:folder+'browser-node.png'});
    assert.deepEqual(writes,Array(3).fill('POST /api/workbench/spaces/plant/graphs/pressure/sampling-trial'));
  }
  assert.deepEqual(errors,[]);
}finally{
  await browser.close();
  await vite.close();
}
