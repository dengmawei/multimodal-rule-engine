import {reviewPage, finishReview} from './proxy-review/record.mjs';
import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button} from './asset-flow.mjs';
import {begin,original} from './rehearsal/exchange.mjs';

const {number,snapshot,token,output,stage,graph,run,version,changed,expected,operation,monitor,lose,traceFolder}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await reviewPage(browser,stage,{viewport:{width:1440,height:900}});
page.setDefaultTimeout(85000);
const space=snapshot.ref.spaceId;
const origin='http://127.0.0.1:'+number;
const base=origin+'/api/control/spaces/'+space;
const versions=base+'/point-rules/'+graph;
const headers={Authorization:'Bearer '+token};
const click=name=>button(page,name).click();
const panel=page.getByTestId('point-versions');
const dialog=page.getByRole('dialog');
const report={stage,commands:[]};
const shot=(name,part=page)=>part.screenshot({path:join(output,name+'.png'),animations:'disabled'});
const read=async url=>{
  const response=await page.request.get(url,{headers});
  assert.equal(response.status(),200);
  return response.json();
};
page.on('response',r=>{
  if(r.status()>=400)console.log(r.request().method(),r.url().split('?')[0],r.status());
});
const name=stage.slice('transfer-'.length);
async function command(action){
  const graphAction=['START','PUBLISH'].includes(action);
  const path=(graphAction?versions:base+'/runs/'+run)+'/commands';
  const [first,confirm]={
    START:['启动已发布版','启动'],PUBLISH:['发布此修订','发布'],ACTIVATE:['切换版本','切换版本'],
    ROLLBACK:['回退版本','回退版本'],STOP:['停止规则','停止规则'],PAUSE:['暂停规则','暂停规则'],RESUME:['恢复规则','恢复规则']
  }[action];
  const done=Promise.withResolvers();

  let writes=0;
  await page.route(path,async route=>{
    writes++;
    if(writes!==1) return route.abort();
    const body=route.request().postDataJSON();
    const trace=traceFolder && begin(traceFolder,stage,path,'POST',body);
    let response,receipt;
    try {
      response=await route.fetch({timeout:90000,maxRedirects:0,maxRetries:0,
        ...(trace?{headers:{...await route.request().allHeaders(),...trace.headers}}:{})});
      receipt=await response.json().catch(()=>null);
      trace?.end(response.status(),receipt);
      if(response.status()!==200 || !receipt) throw new Error('交接命令响应异常');
    } catch {
      await route.abort().catch(()=>{});
      if(trace) await original(page.request,traceFolder,stage+'-original',path,headers,body).catch(()=>{});
      done.resolve({failed:true});
      return;
    }
    console.log(name,action,response.status(),receipt.phase,receipt.reason||receipt.code||receipt.effectiveVersion);
    done.resolve({receipt,body});
    if(lose)await route.abort();
    else await route.fulfill({response});
  });
  await click(first);
  await click('核对并'+confirm);
  await click('确认提交');
  const {body,receipt,failed}=await done.promise;
  assert.ok(!failed,'交接命令响应异常，保留原号查证结果');
  if(traceFolder) {
    // 即使随后的页面核对失败，也保留这次提交的原号查证。
    const checked=await original(page.request,traceFolder,stage+'-original',path,headers,body);
    assert.deepEqual(checked,receipt);
  }

  assert.equal(body.action,action);
  assert.equal(receipt.phase,expected?'REJECTED':'CONFIRMED',JSON.stringify(receipt));
  if(expected)assert.equal(receipt.reason,expected);
  if(lose){
    await expect(dialog).toContainText('结果待核实');
    await shot('activation-unknown',dialog);
  }
  // 恢复也需按原修订规划。若页面先达到等待上限，拿到终局回执后仅查原命令。
  if(lose||await button(page,'查证原请求').isVisible())await click('查证原请求');
  await expect(dialog).toContainText(expected||'已确认',{timeout:25000});
  await shot(name+'-'+action,dialog);
  await click('关闭');
  await click('结束核对');
  assert.equal(writes,1);
  await page.unroute(path);
  if(traceFolder) {
    // 本轮预演仅查原号。历史幂等专项另行运行，不能借显式重放消除结果未知。
    report.commands.push({receipt,writes,lose:!!lose,lookup:'identical'});
    return;
  }
  assert.deepEqual(await read(path+'/'+body.requestId),receipt);
  const duplicate=await page.request.post(path,{headers,data:body});
  assert.deepEqual(await duplicate.json(),receipt);
  report.commands.push({receipt,writes,lose:!!lose,replay:'identical'});
}
async function change(){
  if(changed){
    await page.locator('.graph-node-handle').first().click();
    await button(page,'从资产选点').last().click();
    await page.getByRole('combobox',{name:'机组',exact:true}).last().selectOption('G1');
    await page.getByRole('combobox',{name:'绑定快照'}).last().selectOption('2');
    await Promise.all([page.waitForResponse(r=>r.url().endsWith('/plan-preview')),
      click('选择驱动端温度 · properties.de')]);
    // 选点不会替用户覆盖关联节点。明确同步同一份 R2，再提交整图。
    const field=page.getByLabel('配置 JSON');
    const ref=JSON.parse(await field.inputValue()).snapshot;
    assert.equal(ref.revision,'2');
    await page.locator('.graph-node-handle').nth(1).click();
    if(!await field.isVisible())await page.getByText('高级设置',{exact:true}).last().click();
    const config=JSON.parse(await field.inputValue());
    const plan=page.waitForResponse(r=>r.url().endsWith('/plan-preview'));
    await field.fill(JSON.stringify({...config,snapshot:ref}));
    await field.blur();
    await plan;
  }
  await page.locator('.graph-node-handle').nth(3).click();
  const field=page.getByLabel('配置 JSON');
  if(!await field.isVisible())await page.getByText('高级设置',{exact:true}).last().click();
  const config=JSON.parse(await field.inputValue());
  config.ruleVersion=version;
  config.targets=[{id:'A',bindingRevision:'7'},{id:'B',bindingRevision:'1'}];
  const plan=page.waitForResponse(r=>r.url().endsWith('/plan-preview'));
  await field.fill(JSON.stringify(config));
  await field.blur();
  const analysis=(await (await plan).json()).analysis;
  assert.equal(analysis.status,'VALID',JSON.stringify(analysis.diagnostics));
  const saved=page.waitForResponse(r=>r.url().endsWith('/saves'));
  await click('保存草稿');
  assert.equal((await (await saved).json()).phase,'COMMITTED');
}
async function view(){
  const region=page.getByRole('region',{name:'版本交接'});
  await region.locator('summary').first().click();
  await expect(region).toContainText('回执待确认');
  for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]){
    await page.setViewportSize({width,height});
    await region.locator('summary').first().scrollIntoViewIfNeeded();
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await shot('handoff-'+width);
  }
  const diagnosis=page.getByRole('region',{name:'运行诊断'});
  await diagnosis.locator('.graph-node-handle').first().click();
  await expect(diagnosis.locator('.graph-node-selected')).toHaveCount(1);
  await click('返回运行总览');
  await page.getByLabel('查询正式运行').fill(graph);
  await page.locator('button.obs-row').filter({hasText:run}).click();
  await expect(region).toContainText('回退受限');
  await expect(button(page,'回退版本')).toHaveCount(0);
  const refresh=page.waitForResponse(r=>r.url()===base+'/runs'&&r.request().method()==='GET');
  await button(page,'重查交接记录').click();
  assert.equal((await refresh).status(),200);
  await expect(region).toContainText('回执待确认');
  await expect(button(page,'回退版本')).toHaveCount(0);
}
try{
  await page.goto(origin+'/?space='+space+(monitor?'&view=run&operation='+run+'&group=G1':'&view=graph&graph='+graph));
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  if(version)await change();
  if(!monitor){
    await panel.locator('summary').click();
    await expect(panel).toContainText('已发布 ·',{timeout:30000});
  }
  if(name==='initial'){
    await command('PUBLISH');
    await command('START');
  }else if(name==='previous')await view();
  else {
    if(name==='reverse'){
      const region=panel.getByRole('region',{name:'版本交接'});
      // 业务页默认折叠分区进度。回退前核对同一交接记录的最近提交与下一计算位置。
      await region.getByRole('button',{name:'展开运维详情',exact:true}).click();
      await expect(region.getByRole('button',{name:'收起运维详情',exact:true})).toHaveAttribute('aria-expanded','true');
      await expect(region).toContainText('4 · 仅更新状态');
      await expect(region.locator('[data-label="下一计算"]')).toHaveText('5');
      await expect(region).toContainText('移除目标 B');
      await shot('state-only',region);
    }
    await command(operation);
  }
  report.after=await read(versions);
  if(changed){
    await expect(panel).toContainText('无法继承状态');
    await expect(button(page,'切换版本')).toHaveCount(0);
    await shot('incompatible',panel);
  }
  if(version==='V4')await shot('candidate',panel);
  writeFileSync(join(output,stage+'.json'),JSON.stringify(report,null,2));
}catch(error){
  console.log('failed',stage,await page.locator('[role=alert]').allTextContents());
  await shot('failure-'+stage);
  throw error;
}finally{await finishReview(browser);}
