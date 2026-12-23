import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {chromium,expect} from '@playwright/test';

// 所有请求（含发布命令）经同一 Nginx，凭据仅从标准输入读取，不落盘。
const {number,snapshot,token,reader,editor,other,output,stage,graph,result,mysql}=JSON.parse(readFileSync(0,'utf8'));
const space=snapshot.ref.spaceId;
const origin='http://127.0.0.1:'+number;
const path='/api/workbench/spaces/'+space;
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1500,height:960}});
page.setDefaultTimeout(20000);
const click=name=>page.getByRole('button',{name,exact:true}).click();
const shot=name=>page.screenshot({path:join(output,name+'.png'),animations:'disabled'});
const uuid=()=>crypto.randomUUID();
async function api(url,data,status=200,actor=token){
  const response=await page.request.fetch(origin+path+url,{headers:{Authorization:'Bearer '+actor},
    method:data?'POST':'GET',data,maxRedirects:0,timeout:100000});
  const body=await response.json();
  assert.equal(response.status(),status,url+' '+(body.code??''));
  return body;
}
async function capture(url,action){
  const [response]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(url),{timeout:100000}),action()]);
  const body=await response.json();
  assert.ok(response.ok(),url+' '+response.status()+' '+body.code);
  return {body,input:response.request().postDataJSON()};
}
async function login(id){
  await page.goto(origin+'/?space='+space+'&view=graph&graph='+id);
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  await expect(page.locator('.graph-node-handle')).toHaveCount(4);
}
async function history(id){
  await click('场景模板');
  await page.getByRole('button',{name:new RegExp(id)}).first().click();
  await page.getByLabel('模板修订').selectOption('1');
}
function unbound(row,source){
  assert.deepEqual(row.templateSource,source);
  assert.equal(row.revision,'0');
  assert.equal(row.analysis.status,'PARTIAL');
  const doc=JSON.parse(row.graphJson);
  assert.equal(doc.nodes.length,4);
  assert.equal(doc.edges.length,3);
  assert.doesNotMatch(row.graphJson,/snapshot|sourceInstanceId|ruleVersion|targets|members":\[|bindingRevision|P101|P102/);
  assert.equal(JSON.parse(doc.nodes.find(n=>n.nodeId==='associate').configJson).validForMillis,15000);
}
async function create(){
  const url='/graphs/'+graph;
  const original=await api(url);
  const reviewUrl=url+'/revisions/'+original.revision+'/scenario-template-review';
  const messages=readFileSync('../build-verification/src/test/resources/group-temperature/v1/readings.jsonl','utf8')
    .trim().split(/\r?\n/).slice(0,4);
  const trial={graphRevision:original.revision,planFingerprint:original.analysis.plan.planFingerprint,
    selectedNodeId:null,messages};
  const selectedNodeId=JSON.parse(original.graphJson).nodes.find(n=>n.operatorType==='gewu.member.association').nodeId;
  await api(url+'/point-trial',{...trial,selectedNodeId});
  assert.equal((await api(reviewUrl,null,422)).code,'TEMPLATE_TRIAL_REQUIRED');
  await api(url+'/point-trial',{...trial,messages:messages.slice(0,1)});
  assert.equal((await api(reviewUrl,null,422)).code,'TEMPLATE_TRIAL_REQUIRED');
  const report=await api(url+'/point-trial',trial);
  assert.deepEqual(report.steps.map(s=>s.meanC),[null,25,30,35]);
  const stale=await api(reviewUrl);
  await api(url+'/point-trial',trial);
  const draftUrl='/scenario-template-drafts';
  const name='循环泵驱动端均温';
  assert.equal((await api(draftUrl,{requestId:uuid(),name,graphId:graph,graphRevision:trial.graphRevision,
    planFingerprint:trial.planFingerprint,reviewId:stale.reviewId,reportId:stale.trial.reportId},409)).code,'TEMPLATE_REVIEW_STALE');
  console.log('PASS trial and stale proof');
  await login(graph);
  await click('另存为模板草稿');
  await page.getByLabel('模板名称').fill(name);
  const {body:draft,input}=await capture(draftUrl,()=>click('确认另存模板草稿'));
  await expect(page.getByRole('dialog')).toContainText('尚未发布');
  await click('关闭回执');
  assert.deepEqual(await api('/scenario-template-draft-requests/'+input.requestId),draft);
  const templateId=draft.templateId;
  const catalog='/scenario-templates';
  assert.ok(!(await api(catalog)).items.some(row=>row.templateId===templateId));
  for(const currentRevision of ['0','1']){
    const id=currentRevision==='0'?templateId:(await api(draftUrl,{...input,requestId:uuid()})).templateId;
    const command={requestId:uuid(),templateId,currentRevision};
    const reply=await api(draftUrl+'/'+id+'/publish',command);
    assert.equal(reply.revision,String(Number(currentRevision)+1));
    assert.deepEqual(await api('/scenario-publish-requests/'+command.requestId),reply);
  }
  console.log('PASS publish R1 R2');
  const source={templateId,templateRevision:'1'};
  const apply='/scenario-drafts';
  const title='泵组均温 · 独立规则';
  const command={requestId:uuid(),...source,title};
  const disable=catalog+'/'+templateId+'/disable';
  const stop={requestId:uuid(),currentRevision:'2'};
  await api(catalog,null,403,other);
  assert.equal((await api(apply,command,403,reader)).code,'GRAPH_WRITE_FORBIDDEN');
  await api(disable,stop,403,editor);
  assert.equal((await api(disable,{...stop,currentRevision:'1'},409)).code,'TEMPLATE_REVISION_CONFLICT');
  assert.equal((await api(apply,{...command,overrides:[{id:'validForMillis',value:'90000'}]},422)).code,
    'TEMPLATE_PARAMETER_INVALID');
  await history(templateId);
  await page.getByLabel('独立规则名称').fill(title);
  await shot('history');
  const {body:created,input:request}=await capture(apply,()=>click('生成独立草稿'));
  assert.deepEqual(await api(apply,request),created);
  await api(apply,{...request,title:'冲突请求'},409);
  await api('/scenario-draft-requests/'+request.requestId,null,404,editor);
  const id=created.graphId;
  const read='/graphs/'+id;
  unbound(await api(read),source);
  await click('打开独立草稿');
  await expect(page.locator('.graph-origin')).toContainText(templateId+' · 修订 1');
  await expect(page.locator('.wire')).toHaveCount(3);
  await shot('unbound');
  console.log('PASS independent R0 and scope checks');
  const node=i=>page.locator('.graph-node-handle').nth(i);
  await node(0).click();
  await click('从资产选点');
  await page.getByRole('combobox',{name:'机组',exact:true}).selectOption('G1');
  await page.getByRole('combobox',{name:'绑定快照'}).selectOption('1');
  await capture('/plan-preview',()=>click('选择驱动端温度 · properties.de'));
  await node(3).click();
  for(const [label,value] of [['输出规则版本','V3'],['输出目标 ID','A'],['目标绑定修订','7']])
    await page.getByLabel(label).fill(value);
  const preview=await capture('/plan-preview',()=>click('指定输出目标'));
  assert.equal(preview.body.analysis.status,'VALID');
  await capture('/saves',()=>click('保存草稿'));
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  const saved=await api(read);
  assert.deepEqual(saved.templateSource,source);
  assert.equal(saved.analysis.status,'VALID');
  assert.deepEqual(await api(url),original);
  await shot('rebound');
  await click('另存为独立规则');
  await page.getByLabel('独立规则名称').fill('独立副本');
  const {body:copy}=await capture(apply,()=>click('确认另存'));
  assert.deepEqual(copy.copyFrom,{graphId:id,revision:'1'});
  unbound(await api('/graphs/'+copy.graphId),source);
  await click('关闭回执');
  const options={...command,overrides:[{id:'validForMillis',value:'15000'}]};
  const [parameterized,repeated]=await Promise.all([api(apply,options,200,editor),api(apply,options,200,editor)]);
  assert.deepEqual(repeated,parameterized);
  assert.deepEqual(parameterized.overrides,options.overrides);
  unbound(await api('/graphs/'+parameterized.graphId),source);
  // 编辑者能创建实例，仍无权对已绑定的独立规则执行试算或读取试算审阅。
  await api(read+'/point-trial',{...trial,graphRevision:saved.revision,
    planFingerprint:saved.analysis.plan.planFingerprint},403,editor);
  await api(read+'/revisions/'+saved.revision+'/scenario-template-review',null,403,editor);
  assert.equal(new Set([graph,id,copy.graphId,parameterized.graphId]).size,4);
  console.log('PASS rebind, save, copy, parameters');
  await page.getByLabel('模板修订').selectOption('2');
  await click('停用模板');
  const {body:disabled}=await capture(disable,()=>click('确认停用全部修订'));
  assert.deepEqual(await api('/scenario-disable-requests/'+disabled.requestId),disabled);
  for(const templateRevision of ['1','2'])
    assert.equal((await api(apply,{...command,templateRevision,requestId:uuid()},409)).code,'TEMPLATE_DISABLED');
  assert.deepEqual(await api(apply,request),created);
  return {source,created,request,copy:copy.graphId,original:graph,means:report.steps.map(s=>s.meanC),
    concurrentGraph:parameterized.graphId,disabled:disabled.requestId,
    fingerprint:saved.analysis.plan.planFingerprint};
}
async function restart(){
  const {source,created,request,copy,original,fingerprint}=result;
  assert.deepEqual(await api('/scenario-draft-requests/'+request.requestId),created);
  assert.deepEqual(await api('/scenario-drafts',request),created);
  assert.equal((await api('/scenario-disable-requests/'+result.disabled)).state,'DISABLED');
  unbound(await api('/graphs/'+result.concurrentGraph),source);
  const saved=await api('/graphs/'+created.graphId);
  assert.deepEqual(saved.templateSource,source);
  assert.equal(saved.analysis.plan.planFingerprint,fingerprint);
  assert.equal((await api('/graphs/'+original)).analysis.status,'VALID');
  unbound(await api('/graphs/'+copy),source);
  const row=(await api('/scenario-templates')).items.find(t=>t.templateId===source.templateId);
  assert.equal(row.state,'DISABLED');
  assert.deepEqual(row.revisions.map(r=>r.revision),['2','1']);
  await login(created.graphId);
  await history(source.templateId);
  await expect(page.getByText(/模板已停用。所有修订/)).toBeVisible();
  await expect(page.getByRole('button',{name:'生成独立草稿'})).toHaveCount(0);
  await shot('disabled');
  return {mysql,chrome:browser.version(),...result,state:row.state,history:row.revisions.map(r=>r.revision)};
}
try{
  const evidence=stage==='scenario-create'?await create():await restart();
  writeFileSync(join(output,stage+'.json'),JSON.stringify(evidence,null,2)+'\n');
}catch(error){
  console.error(stage,await page.locator('[role=alert]').allTextContents());
  await shot('failure-'+stage).catch(()=>{});
  throw error;
}finally{await browser.close();}
