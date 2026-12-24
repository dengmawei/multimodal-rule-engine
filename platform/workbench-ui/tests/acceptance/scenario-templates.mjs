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
  assert.equal(row.analysis.plan,undefined);
  assert.deepEqual(JSON.parse(row.editorStateJson),{});
  assert.doesNotMatch(JSON.stringify(row),/fixture-private|credential|accessToken|secretKey|workerId|runId|grantId|P103/);
  assert.doesNotMatch(row.graphJson,/snapshot|sourceInstanceId|ruleVersion|targets|members":\[|bindingRevision|P101|P102/);
  assert.equal(JSON.parse(doc.nodes.find(n=>n.nodeId==='associate').configJson).validForMillis,15000);
}
function bound(row,source,groupId,members){
  assert.deepEqual(row.templateSource,source);
  assert.equal(row.analysis.status,'VALID');
  const nodes=JSON.parse(row.graphJson).nodes;
  const config=id=>JSON.parse(nodes.find(n=>n.nodeId===id).configJson);
  const input=config('input'),group=config('associate'),sink=config('output');
  assert.equal(input.snapshot.groupId,groupId);
  assert.deepEqual(input.snapshot,group.snapshot);
  assert.equal(input.fieldPath,'properties.de');
  assert.equal(group.groupId,groupId);
  assert.deepEqual(group.members,members);
  assert.equal(group.validForMillis,15000);
  assert.deepEqual(sink.targets,[{id:'A',bindingRevision:'7'}]);
  return {graphId:row.graphId,title:row.title,revision:row.revision,source,
    snapshot:input.snapshot,members:group.members,fieldPath:input.fieldPath,validForMillis:group.validForMillis,
    ruleVersion:sink.ruleVersion,targets:sink.targets,fingerprint:row.analysis.plan.planFingerprint};
}
async function bindGroup(groupId){
  const node=i=>page.locator('.graph-node-handle').nth(i);
  await node(0).click();
  await click('从资产选点');
  await page.getByRole('combobox',{name:'机组',exact:true}).selectOption(groupId);
  await page.getByRole('combobox',{name:'绑定快照'}).selectOption('1');
  await capture('/plan-preview',()=>click('选择驱动端温度 · properties.de'));
  await node(3).click();
  for(const [label,value] of [['输出规则版本','V3'],['输出目标 ID','A'],['目标绑定修订','7']])
    await page.getByLabel(label).fill(value);
  const preview=await capture('/plan-preview',()=>click('指定输出目标'));
  assert.equal(preview.body.analysis.status,'VALID');
  await capture('/saves',()=>click('保存草稿'));
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
}
async function edit(row,title,editorStateJson=row.editorStateJson){
  const reply=await api('/graphs/'+row.graphId+'/saves',{saveId:uuid(),expectedRevision:row.revision,
    title,graphJson:row.graphJson,editorStateJson});
  assert.equal(reply.phase,'COMMITTED');
  const edited=await api('/graphs/'+row.graphId);
  assert.equal(edited.title,title);
  assert.equal(edited.revision,'2');
  return edited;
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
  const detail=catalog+'/'+templateId+'/revisions/';
  assert.equal((await api(detail+'1',null,404)).code,'TEMPLATE_REVISION_NOT_FOUND');
  let first;
  assert.ok(!(await api(catalog)).items.some(row=>row.templateId===templateId));
  for(const currentRevision of ['0','1']){
    const id=currentRevision==='0'?templateId:(await api(draftUrl,{...input,requestId:uuid()})).templateId;
    const command={requestId:uuid(),templateId,currentRevision};
    const reply=await api(draftUrl+'/'+id+'/publish',command);
    assert.equal(reply.revision,String(Number(currentRevision)+1));
    assert.deepEqual(await api('/scenario-publish-requests/'+command.requestId),reply);
    if(currentRevision==='0')first=await api(detail+'1',null,200,reader);
  }
  assert.deepEqual(await api(detail+'1'),first);
  await api(detail+'1',null,403,other);
  assert.equal((await api(detail+'3',null,404)).code,'TEMPLATE_REVISION_NOT_FOUND');
  const latest=await api(detail+'2');
  assert.deepEqual(latest,{...first,templateRevision:'2'});
  const {roles,parameters}=first.definition;
  assert.deepEqual(Object.values(roles).map(r=>[r.nodeId,r.portId,r.field]).sort(),
    [['associate','members','members'],['input','reading','temperature'],['output','result','mean']]);
  assert.deepEqual(parameters[0].range,{nodeId:'associate',min:'15000',max:'15000',unit:'ms'});
  assert.doesNotMatch(JSON.stringify(first),/P101|P102|P103|fixture-private|grantId|runId|workerId|credential/);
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
  assert.equal((await api(apply,{...command,grantId:'fixture-private'},400)).code,'INVALID_GRAPH_REQUEST');
  await history(templateId);
  await page.getByLabel('独立规则名称').fill(title);
  await shot('history');
  const {body:created,input:request}=await capture(apply,()=>click('生成独立草稿'));
  assert.deepEqual(await api(apply,request),created);
  await api(apply,{...request,title:'冲突请求'},409);
  await api('/scenario-draft-requests/'+request.requestId,null,404,editor);
  const id=created.graphId;
  const read='/graphs/'+id;
  const initial=await api(read);
  unbound(initial,source);
  const upgrade={templateId,original:'1',revision:'2',choice:'latest'};
  const submit=parameterUpgrade=>({saveId:uuid(),title,expectedRevision:initial.revision,
    graphJson:initial.graphJson,editorStateJson:JSON.stringify({parameterUpgrade})});
  for(const invalid of [{original:'2'},{revision:'3'},{templateId:'other'},{choice:'unknown'}])
    assert.equal((await api(read+'/saves',submit({...upgrade,...invalid}),409)).code,'TEMPLATE_REVISION_CONFLICT');
  assert.deepEqual(await api(read),initial);
  const doc=JSON.parse(initial.graphJson);
  assert.deepEqual(doc.nodes.map(({configJson,...node})=>node),first.nodes);
  assert.deepEqual(doc.edges,first.definition.edges);
  writeFileSync(join(output,'revision.json'),JSON.stringify(first,null,2)+'\n');
  await click('打开独立草稿');
  await expect(page.locator('.graph-origin')).toContainText(templateId+' · 修订 1');
  await expect(page.locator('.wire')).toHaveCount(3);
  await shot('unbound');
  console.log('PASS independent R0 and scope checks');
  // 当前包只允许 15 秒。先制造本地越界值，再从真实 R2 声明恢复，不能把现场值带到新版。
  await click('业务配置');
  const validity=page.getByRole('region',{name:'业务配置与试算'}).getByLabel('采样时效（秒）');
  await validity.fill('20');
  await validity.blur();
  await click('模板升级');
  const diff=page.getByRole('dialog',{name:'模板升级 · 三方差异'});
  await expect(diff).toContainText('当前值超出新版范围');
  await expect(diff.getByLabel('保留当前值')).toBeDisabled();
  await diff.getByLabel('采用新版默认').check();
  await shot('parameter-upgrade');
  await capture('/plan-preview',()=>click('应用到当前草稿'));
  await expect(validity).toHaveValue('15');
  await click('收起业务配置');
  await bindGroup('G1');
  const saved=await api(read);
  assert.deepEqual(JSON.parse(saved.editorStateJson).parameterUpgrade,{templateId,original:'1',revision:'2',choice:'latest'});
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
  const secondSource={templateId,templateRevision:'2'};
  const second=await api(apply,{requestId:uuid(),...secondSource,title:'第二组独立均温'});
  const secondPath='/graphs/'+second.graphId;
  unbound(await api(secondPath),secondSource);
  await login(second.graphId);
  await bindGroup('G2');
  const rebound=await api(secondPath);
  const before=[bound(saved,source,'G1',['P101','P102']),bound(rebound,secondSource,'G2',['P102','P103'])];
  assert.notEqual(before[0].snapshot.contentDigest,before[1].snapshot.contentDigest);
  assert.notEqual(before[0].fingerprint,before[1].fingerprint);
  await shot('second-group');
  // 只使用合成哨兵，确认已保存的编辑器私有内容不会经另存进入新图或回执。
  const privateState=JSON.stringify({accessToken:'fixture-private',secretKey:'fixture-private',
    grantId:'fixture-private',workerId:'fixture-private',runId:'fixture-private'});
  const updated=await edit(rebound,'G2 独立修订',privateState);
  assert.deepEqual(JSON.parse(updated.editorStateJson),JSON.parse(privateState));
  assert.deepEqual(await api(read),saved);
  const copyCommand={requestId:uuid(),...secondSource,title:'G2 副本',copyFrom:{graphId:second.graphId,revision:'2'}};
  const stripped=await api(apply,copyCommand);
  assert.doesNotMatch(JSON.stringify(stripped),/fixture-private/);
  unbound(await api('/graphs/'+stripped.graphId),secondSource);
  assert.equal((await api(apply,{...copyCommand,requestId:uuid(),templateRevision:'1'},409)).code,'TEMPLATE_REVISION_CONFLICT');
  assert.equal((await api(apply,{...copyCommand,requestId:uuid(),copyFrom:{graphId:second.graphId,revision:'1'}},409)).code,
    'GRAPH_REVISION_CONFLICT');
  await history(templateId);
  await page.getByLabel('模板修订').selectOption('2');
  await click('停用模板');
  // 两个请求均经代理。按实际裁决查证，要么完整生成独立图，要么拒绝且没有成功回执。
  const racing={...command,requestId:uuid()};
  const [{body:disabled},response]=await Promise.all([
    capture(disable,()=>click('确认停用全部修订')),
    page.request.post(origin+path+apply,{headers:{Authorization:'Bearer '+token},data:racing,maxRedirects:0})
  ]);
  const decision=await response.json();
  const lookup='/scenario-draft-requests/'+racing.requestId;
  if(response.status()===200){
    assert.deepEqual(await api(lookup),decision);
    unbound(await api('/graphs/'+decision.graphId),source);
  }else{
    assert.equal(response.status(),409);
    assert.equal(decision.code,'TEMPLATE_DISABLED');
    assert.equal((await api(lookup,null,404)).code,'TEMPLATE_REQUEST_NOT_FOUND');
  }
  assert.deepEqual(await api('/scenario-disable-requests/'+disabled.requestId),disabled);
  for(const templateRevision of ['1','2'])
    assert.equal((await api(apply,{...command,templateRevision,requestId:uuid()},409)).code,'TEMPLATE_DISABLED');
  assert.deepEqual(await api(apply,request),created);
  assert.equal((await api(apply,{...copyCommand,requestId:uuid()},409)).code,'TEMPLATE_DISABLED');
  const edited=await edit(saved,'G1 停用后修订');
  assert.deepEqual(await api(secondPath),updated);
  assert.deepEqual(await api(url),original);
  const after=[bound(edited,source,'G1',['P101','P102']),bound(updated,secondSource,'G2',['P102','P103'])];
  console.log('PASS two independent groups, stripped private state, disable and edit');
  return {source,created,request,copy:copy.graphId,original:graph,means:report.steps.map(s=>s.meanC),
    concurrentGraph:parameterized.graphId,disabled:disabled.requestId,before,after,stripped:stripped.graphId,
    disableRace:decision.code??decision.graphId,fingerprint:edited.analysis.plan.planFingerprint};
}
async function restart(){
  const {source,created,request,copy,original,fingerprint}=result;
  assert.deepEqual(await api('/scenario-draft-requests/'+request.requestId),created);
  assert.deepEqual(await api('/scenario-drafts',request),created);
  assert.equal((await api('/scenario-disable-requests/'+result.disabled)).state,'DISABLED');
  unbound(await api('/graphs/'+result.concurrentGraph),source);
  const saved=await api('/graphs/'+created.graphId);
  assert.deepEqual(saved.templateSource,source);
  const parameterUpgrade=JSON.parse(saved.editorStateJson).parameterUpgrade;
  assert.deepEqual(parameterUpgrade,{templateId:source.templateId,original:'1',revision:'2',choice:'latest'});
  assert.equal(saved.analysis.plan.planFingerprint,fingerprint);
  for(const expected of result.after){
    const row=await api('/graphs/'+expected.graphId);
    assert.deepEqual(bound(row,expected.source,expected.snapshot.groupId,expected.members),expected);
    // 仅留本轮临时资产的业务图和版本。排除布局、完整计划、请求头与试算载荷。
    assert.doesNotMatch(row.graphJson,/fixture-private|accessToken|secretKey|grantId|workerId|runId/);
    writeFileSync(join(output,expected.snapshot.groupId+'.json'),
      JSON.stringify({graphId:row.graphId,title:row.title,revision:row.revision,templateSource:row.templateSource,
        graph:JSON.parse(row.graphJson)},null,2)+'\n');
  }
  unbound(await api('/graphs/'+result.stripped),result.after[1].source);
  assert.deepEqual(await api('/scenario-templates/'+source.templateId+'/revisions/1'),
    JSON.parse(readFileSync(join(output,'revision.json'),'utf8')));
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
  return {mysql,chrome:browser.version(),...result,parameterUpgrade,state:row.state,history:row.revisions.map(r=>r.revision)};
}
try{
  const evidence=stage==='scenario-create'?await create():await restart();
  writeFileSync(join(output,stage+'.json'),JSON.stringify(evidence,null,2)+'\n');
}catch(error){
  console.error(stage,await page.locator('[role=alert]').allTextContents());
  await shot('failure-'+stage).catch(()=>{});
  throw error;
}finally{await browser.close();}
