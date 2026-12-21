import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {button,confirmBinding} from './asset-flow.mjs';

// 浏览器只连本轮 Nginx。调用控制 API 准备外部成员变更，不替换任何业务响应。
const {number,snapshot,token,output,stage,graph,samples}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1440,height:960}});
page.setDefaultTimeout(15000);
const space=snapshot.ref.spaceId;
const origin='http://127.0.0.1:'+number;
const headers={Authorization:'Bearer '+token};
const assets=origin+'/api/control/spaces/'+space+'/assets';
const graphs=origin+'/api/workbench/spaces/'+space+'/graphs';
const preview=page.getByTestId('point-preview');
const node=i=>page.locator('.graph-node-handle').nth(i);
const click=name=>button(page,name).click();
const report={stage,decisions:[],previews:[]};
const shot=async(name,part=page)=>part.screenshot({path:join(output,name+'.png'),animations:'disabled'});
const request=async(url,data)=>{
  const response=await page.request.fetch(url,{headers,method:data?'POST':'GET',data,maxRedirects:0});
  assert.ok(response.ok(),url+' '+response.status());
  return response.json();
};
const responseTo=async(path,action)=>{
  const [r]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(path),{timeout:100000}),action()]);
  const answer=await r.json();
  assert.ok(r.ok(),path+' '+r.status()+' '+answer.code);
  return answer;
};
async function plan(action,expected){
  const {analysis}=await responseTo('/plan-preview',action);
  const {status,diagnostics}=analysis;
  const codes=diagnostics.map(d=>d.code);
  console.log('plan',status,codes.join(','));
  report.previews.push({status,codes});
  assert.notEqual(status,'FAILED');
  if(expected==='VALID')assert.equal(status,expected);
  else if(expected)assert.ok(codes.includes(expected));
  await expect(page.getByTestId('graph-analysis-status')).toBeVisible();
  return analysis;
}
async function check(phase,code){
  const data=await responseTo('/admission/'+phase,()=>click(phase==='START'?'启动检查':'发布检查'));
  report.decisions.push(data);
  console.log(phase,data.decision.code);
  assert.equal(data.decision.code,code);
  await expect(preview).toContainText(code);
  await expect(button(page,'运行此修订')).toHaveCount(code==='STARTABLE'?1:0);
  await shot(code,preview);
  return data.decision;
}
async function create(){
  await page.getByLabel('新规则名称').fill('G1 循环泵驱动端均温');
  const created=await responseTo('/graphs',()=>click('创建规则'));
  report.graph=created.graphId;
  await page.locator('.temperature-sample summary').click();
  await click('从资产选点');
  await page.getByRole('combobox',{name:'机组',exact:true}).selectOption('G1');
  await page.getByRole('combobox',{name:'绑定快照'}).selectOption('1');
  await click('选择驱动端温度 · properties.de');
  const selects=page.locator('.temperature-sample > label select');
  await expect(selects).toHaveCount(4);
  for(const choice of await selects.all())await choice.selectOption({index:1});
  await plan(()=>click('添加四个节点'));
  for(const [from,to] of [['reading','sample'],['members','collection'],['average','result']]){
    await click('输出 '+from);
    await plan(()=>click('输入 '+to),to==='result'?'VALID':null);
  }
  await expect(page.locator('.wire')).toHaveCount(3);
  await node(1).click();
  const validity=page.getByLabel('有效期（秒）');
  for(const [seconds,code] of [[0,'VALIDITY_INVALID'],[90,'VALIDITY_SCOPE_DENIED'],[15,'VALID']]){
    const result=await plan(async()=>{
      await validity.fill(String(seconds));
      await validity.blur();
    },code);
    if(seconds!==15){
      const diagnostic=result.diagnostics.find(d=>d.code===code);
      assert.equal(diagnostic.fieldPath,'validForMillis');
      assert.equal(diagnostic.portId,'sample');
      await expect(preview).toHaveCount(0);
      await shot(code);
    }
  }
  await expect(preview).toContainText('P101、P102');
  await expect(preview).toContainText('有效期 15 秒');
  await expect(preview).toContainText('目标 A');
  const receipt=await responseTo('/saves',()=>click('保存草稿'));
  assert.equal(receipt.phase,'COMMITTED');
  await expect(button(page,'发布检查')).toBeEnabled({timeout:30000});
  await check('PUBLISH','PUBLISHABLE');
  await check('START','STARTABLE');
}
async function trial(){
  const saved=await request(graphs+'/'+graph);
  const nodes=JSON.parse(saved.graphJson).nodes;
  const associate=nodes.find(n=>n.operatorType==='gewu.member.association').nodeId;
  const whole=stage==='whole';
  await click('隔离试算');
  const dialog=page.getByRole('dialog');
  if(!whole)await dialog.getByLabel('执行范围').selectOption(associate);
  const result=await responseTo('/point-trial',()=>click('开始试算'));
  assert.equal(result.graphId,graph);
  assert.equal(result.graphRevision,saved.revision);
  assert.equal(result.planFingerprint,saved.analysis.plan.planFingerprint);
  assert.equal(result.snapshotDigest,snapshot.ref.contentDigest);
  assert.equal(result.selectedNodeId,whole?null:associate);
  assert.deepEqual(result.steps.map(s=>s.raw),samples);
  assert.deepEqual(result.steps.map(s=>s.position),[0,1,2,3]);
  assert.deepEqual(result.steps.map(s=>s.members.map(m=>[m.assetId,m.status,m.sample?.position??null])),
    [[0,null],[0,1],[2,1],[3,1]].map(([a,b])=>[['P101','VALID',a],['P102',b===null?'NOT_SEEN':'VALID',b]]));
  assert.deepEqual(result.steps.map(s=>s.meanC),whole?[null,25,30,35]:[null,null,null,null]);
  assert.deepEqual(result.steps.flatMap(s=>s.output?[s.output]:[]),whole?[25,30,35].map(meanC=>({
    groupId:'G1',meanC,ruleVersion:'V3',targets:[{id:'A',bindingRevision:'7'}]
  })):[]);
  const table=dialog.getByTestId('trial-report');
  await expect(table).toContainText('尚未采样');
  await expect(table).toContainText('P101');
  await expect(table).toContainText('P102');
  await expect(table).toContainText('1767225609000');
  await expect(table.locator('tbody tr')).toHaveCount(4);
  if(whole){
    await expect(table).toContainText('拟输出 3 次');
    for(const value of [25,30,35])await expect(table).toContainText('A R7 · '+value+' ℃');
  }else{
    await expect(table).not.toContainText('均温');
    await expect(table).not.toContainText('拟输出');
  }
  await table.locator('summary').first().click();
  await expect(table.locator('pre').first()).toHaveText(samples[0]);
  await shot(stage,dialog);
  report.trial=result;
}
async function repair(late){
  const before=await request(graphs+'/'+graph);
  const [group]=(await request(assets)).groups;
  const members=['P101','P102','P103'];
  if(!group.members.includes('P103')){
    await request(assets+'/groups',{id:'G1',expectedRevision:group.revision,members});
  }
  const changed=await check('PUBLISH','MEMBERS_CHANGED');
  assert.deepEqual(changed.added,['P103']);
  assert.deepEqual(changed.missing,['P103']);
  await node(0).click();
  const selected=page.locator('.graph-node-selected');
  const inputId=await selected.getAttribute('data-node-id');
  await click('核对成员与补绑');
  await expect(button(page,'补绑 P103')).toBeVisible();
  await click('取消并返回输入节点');
  await expect(selected).toHaveAttribute('data-node-id',inputId);
  await expect(preview).toContainText('缺绑 P103',{timeout:3000});
  await shot('cancel',preview);

  await click('核对成员与补绑');
  await click('补绑 P103');
  await page.getByRole('button',{name:/cp3de/}).click();
  if(late)return switchDraft();
  await confirmBinding(page,3);
  await expect(button(page,'返回并重查计划')).toBeEnabled();
  await shot('bound');
  const receipt=await responseTo('/admission/PUBLISH',()=>plan(()=>click('返回并重查计划'),'VALID'));
  report.decisions.push(receipt);
  assert.equal(receipt.graphId,graph);
  assert.equal(receipt.graphRevision,before.revision);
  assert.equal(receipt.planFingerprint,before.analysis.plan.planFingerprint);
  const {decision}=receipt;
  assert.equal(decision.code,'MEMBERS_CHANGED');
  assert.deepEqual(decision.added,['P103']);
  assert.deepEqual(decision.missing,[]);
  await expect(selected).toHaveAttribute('data-node-id',inputId);
  await expect(preview).toContainText('新增 P103');
  await expect(preview).not.toContainText('缺绑 P103');
  await expect(preview).toContainText('分母 2');
  await expect(preview).toContainText('快照 R1');
  await expect(button(page,'运行此修订')).toHaveCount(0);
  assert.deepEqual((await request(assets)).groups[0].members,members);
  const after=await request(graphs+'/'+graph);
  assert.ok(before.graphJson);
  assert.equal(after.graphJson,before.graphJson);
  assert.equal(after.revision,before.revision);
  assert.equal(after.analysis.plan.planFingerprint,receipt.planFingerprint);
  report.retained={revision:before.revision,planFingerprint:receipt.planFingerprint,
    snapshot:snapshot.ref,originalMembers:snapshot.members,currentMembers:members,inputId};
  await shot('recheck',preview);
}
async function switchDraft(){
  const other=await request(graphs,{requestId:crypto.randomUUID(),title:'独立空白草稿'});
  const received=Promise.withResolvers(),release=Promise.withResolvers();
  // 真实 POST 经 Nginx 落库，只延迟向旧页面交付原响应。不得补造成功回执。
  await page.route('**/assets/bindings',async route=>{
    const response=await route.fetch({maxRedirects:0});
    received.resolve(response.status());
    await release.promise;
    await route.fulfill({response});
  },{times:1});
  let previews=0;
  page.on('request',r=>{if(r.url().endsWith('/plan-preview'))previews++;});
  await page.getByRole('dialog').getByRole('checkbox').check();
  await click('确认绑定');
  try{
    assert.equal(await received.promise,200);
    await page.goBack();
    await click('切换 / 新建');
    await page.getByLabel('规则 ID',{exact:true}).fill(other.graphId);
    await click('打开规则');
    await expect(page).toHaveURL(new RegExp('graph='+other.graphId+'&revision=0'));
    await responseTo('/assets/bindings',()=>release.resolve());
    const asset=(await request(assets)).assets.find(a=>a.assetId==='P103');
    assert.equal(asset.points.find(p=>p.businessPointId==='bp103de').binding.acquisitionPointId,'cp3de');
    await expect(page).toHaveURL(new RegExp('graph='+other.graphId+'&revision=0'));
    await expect(page.locator('.graph-node-handle')).toHaveCount(0);
    await expect(preview).toHaveCount(0);
    assert.equal(previews,0);
    report.switch={from:graph,to:other.graphId,previews,bound:'cp3de'};
    await shot('switch');
  }finally{release.resolve();}
}
try{
  await page.goto(origin+'/?space='+space+'&view=graph'+(graph?'&graph='+graph:''));
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  if(stage==='create')await create();
  else if(stage==='whole'||stage==='associate')await trial();
  else if(stage==='repair'||stage==='late')await repair(stage==='late');
  else await check('START',stage);
  writeFileSync(join(output,stage+'.json'),JSON.stringify(report,null,2));
}catch(error){
  console.error('Failed',stage,report.graph,await page.locator('[role=alert]').allTextContents());
  await shot('failure-'+stage);
  throw error;
}finally{
  await browser.close();
}
