import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button} from './asset-flow.mjs';

const {number,snapshot,token,output,stage,graph,run}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1440,height:900}});
page.setDefaultTimeout(30000);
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
async function command(name,lose=false){
  const path=(stage==='publish'?versions:base+'/runs/'+run)+'/commands';
  let writes=0;
  page.on('request',r=>{if(r.url()===path&&r.method()==='POST')writes++;});
  const done=Promise.withResolvers();
  await page.route(path,async route=>{
    const response=await route.fetch({timeout:90000,maxRedirects:0});
    const receipt=await response.json();
    console.log(name,response.status(),receipt.phase,receipt.reason||receipt.code);
    done.resolve({receipt,body:route.request().postDataJSON()});
    if(lose)await route.abort();
    else await route.fulfill({response});
  },{times:1});
  await click(name);
  await click('核对并'+(name==='发布此修订'?'发布':name==='启动已发布版'?'启动':name));
  await click('确认提交');
  const {receipt,body}=await done.promise;
  assert.equal(receipt.phase,'CONFIRMED',receipt.reason||receipt.code);
  if(lose){
    await expect(dialog).toContainText('结果待核实');
    await shot('unknown',dialog);
  }else{
    await expect(dialog).toContainText(/已确认|结果待核实/);
  }
  // 恢复可能先达到页面等待上限。只查原请求，必须得到与实际写回完全相同的终局回执。
  const verified=await button(dialog,'查证原请求').isVisible();
  if(verified){
    await expect(dialog).toContainText(body.requestId);
    const lookup=page.waitForResponse(r=>r.request().method()==='GET'&&r.url()===path+'/'+body.requestId);
    await click('查证原请求');
    const response=await lookup;
    assert.equal(response.status(),200);
    assert.deepEqual(await response.json(),receipt);
  }
  if(lose)assert.ok(verified);
  await expect(dialog).toContainText('已确认');
  assert.equal(writes,1);
  await click('关闭');
  await click('结束核对');
  assert.deepEqual(await read(path+'/'+body.requestId),receipt);
  const duplicate=await page.request.post(path,{headers,data:body});
  assert.deepEqual(await duplicate.json(),receipt);
  const conflict=await page.request.post(path,{headers,data:{...body,controlRevision:'99'}});
  assert.equal(conflict.status(),409);
  assert.equal((await conflict.json()).code,'COMMAND_ID_CONFLICT');
  if(body.action==='PAUSE'){
    // 同一确认页的另一位操作者仍拿着旧修订。原暂停生效后，第二个请求必须返回可查的拒绝。
    const stale={...body,requestId:crypto.randomUUID()};
    const rejected=await (await page.request.post(path,{headers,data:stale})).json();
    assert.equal(rejected.phase,'REJECTED');
    assert.equal(rejected.reason,'CONTROL_REVISION_CONFLICT');
    assert.deepEqual(await read(path+'/'+stale.requestId),rejected);
    report.stale=rejected;
  }
  report.commands.push({receipt,writes,lose,verified,duplicate:'same',collision:409});
  return receipt;
}
async function publish(){
  await panel.locator('summary').click();
  await command('发布此修订');
  const before=await read(versions);
  assert.equal(before.instance,'IDLE');
  assert.equal(before.run,null);
  assert.deepEqual((await read(base+'/runs')).items,[]);
  report.release=before.published.id;
  await page.getByLabel('规则名称',{exact:true}).fill('G1 均温 · 新草稿');
  const saved=page.waitForResponse(r=>r.url().endsWith('/saves'));
  await click('保存草稿');
  assert.equal((await (await saved).json()).phase,'COMMITTED');
  const assets=base+'/assets';
  const [group]=(await read(assets)).groups;
  const change=await page.request.post(assets+'/groups',{headers,data:{id:'G1',expectedRevision:group.revision,
    members:['P101','P102','P103']}});
  assert.ok(change.ok());
  await expect(panel).toContainText('可编辑草稿 R2');
  await click('重查版本');
  await expect(panel).toContainText('新增 P103');
  await expect(panel).toContainText('草稿已变化');
  await shot('versions',panel);
  const receipt=await command('启动已发布版',true);
  report.run=receipt.effectiveOperation;
  report.after=await read(versions);
  assert.equal(report.after.instance,'RUNNING');
  assert.equal(report.after.run.id,report.run);
  assert.equal(report.after.run.graphRevision,'1');
  assert.equal(report.after.run.planFingerprint,before.published.planFingerprint);
  assert.deepEqual(report.after.run.members,['P101','P102']);
  await expect(panel).toContainText('运行实例 · V3');
  await shot('running',panel);
  await click('查看进度与运维操作');
  await expect(page.locator('.obs-commands')).toContainText('暂停规则');
}
async function operate(){
  const action={pause:'暂停规则',resume:'恢复规则',stop:'停止规则'}[stage];
  await expect(button(page,action)).toBeEnabled();
  if(stage==='pause'){
    await click('暂停观察');
    await expect(button(page,action)).toHaveCount(0);
    assert.equal((await read(versions)).instance,'RUNNING');
    await click('返回实时');
  }
  if(stage==='stop'){
    await expect(page.getByRole('region',{name:'运行诊断'})).toContainText('RUN_PACKAGE_REFERENCE_INACTIVE');
    await shot('revoked');
  }
  await command(action);
  const latest=await read(versions);
  assert.equal(latest.instance,{pause:'PAUSED',resume:'RUNNING',stop:'STOPPED'}[stage]);
  await expect(page.locator('.obs-states')).toContainText({pause:'已暂停',resume:'运行中',stop:'已停止'}[stage]);
  if(stage==='pause'){
    for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]){
      await page.setViewportSize({width,height});
      await button(page,'恢复规则').scrollIntoViewIfNeeded();
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      await shot('paused-'+width);
    }
    const diagnosis=page.getByRole('region',{name:'运行诊断'});
    await diagnosis.locator('.graph-node-handle').first().click();
    await expect(diagnosis.locator('.graph-node-selected')).toHaveCount(1);
    await click('返回运行总览');
    await page.getByLabel('查询正式运行').fill(graph);
    await page.locator('button.obs-row').filter({hasText:run}).click();
    await expect(button(page,'恢复规则')).toBeVisible();
  }
  await shot(stage);
}
try{
  await page.goto(origin+'/?space='+space+(stage==='publish'?'&view=graph&graph='+graph:'&view=run&operation='+run+'&group=G1'));
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  if(stage==='publish')await publish();
  else await operate();
  writeFileSync(join(output,stage+'.json'),JSON.stringify(report,null,2));
}catch(error){
  console.log('failed',stage,await page.locator('[role=alert]').allTextContents());
  await shot('failure-'+stage);
  throw error;
}finally{await browser.close();}
