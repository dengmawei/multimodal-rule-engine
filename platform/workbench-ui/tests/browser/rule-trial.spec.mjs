import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir,readFile} from 'node:fs/promises';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};
import {pumps,templates} from '../fixtures/pressure-batch.mjs';

const evidence=process.env.RULE_TRIAL_EVIDENCE;
const plan=JSON.parse(await readFile(new URL('../../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json',import.meta.url)));
const graphId='trial-only-temperature',revision='7',digest=plan.snapshot.contentDigest;
const catalog=Object.entries(plan.nodes).map(([key,node],i)=>({
  operationId:key,packageId:node.packageId,packageVersion:node.packageVersion,operatorType:node.operatorType,
  displayName:['数据输入','成员关联','集合均值','结果输出'][i],state:'AVAILABLE',selection:'LISTED',catalogGeneration:'2',
  packageDigest:Object.keys(guides).find(d=>guides[d].operatorType===node.operatorType&&guides[d].packageVersion===node.packageVersion)
}));
const graph={edges:plan.edges,nodes:catalog.map(({operationId:nodeId,operatorType,packageDigest,catalogGeneration},i)=>({
  nodeId,operatorType,packageDigest,catalogGeneration,configJson:JSON.stringify({...plan.nodes[nodeId].config,
    ...i<2?{snapshot:plan.snapshot}:{}})
}))};
const analysis=g=>({status:'VALID',diagnostics:[],nodes:g.nodes.map(n=>({...n,validationAttempt:'checked',
  normalizedConfigJson:n.configJson,ports:guides[n.packageDigest].ports})),plan:{graphFingerprint:digest,
  planningInputFingerprint:digest,planFingerprint:digest,exchanges:[],stages:[
    {stageId:'read',role:'SOURCE',nodeIds:['input']},{stageId:'calculate',role:'OPERATOR',nodeIds:['associate','mean']},
    {stageId:'capture',role:'SINK',nodeIds:['output']}
  ]}});
const button=(page,name)=>page.getByRole('button',{name,exact:true});
let vite,origin;
test.beforeAll(async()=>{
  if(evidence)await mkdir(evidence,{recursive:true});
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://localhost:'+vite.httpServer.address().port;
});
test.afterAll(async()=>{await vite?.close();});
async function shot(locator,name){
  if(evidence)await locator.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}

// 固定示例独立列出采样位置、两个成员与逐笔期望。仅用于浏览器验收，不包含引擎或持久化。
function pointResult(request,foreign){
  const readings=[10,40,20,30].map((temperature,i)=>({position:i,assetId:i===1?'P102':'P101',
    deviceId:i===1?'D2':'D1',businessPointId:i===1?'second':'first',pointCode:'de',temperature,
    sampleTime:['1767225600000','1767225600000','1767225605000','1767225609000'][i]}));
  return {graphId,graphRevision:revision,planFingerprint:digest,selectedNodeId:request.selectedNodeId,
    groupId:'G1',snapshotDigest:digest,steps:[null,25,30,35].map((meanC,i)=>({
      position:i,raw:request.messages[i],reading:readings[i],complete:i>0,
      members:[{assetId:'P101',status:'VALID',sample:readings[[0,0,2,3][i]]},
        {assetId:'P102',status:i?'VALID':'NOT_SEEN',sample:i?readings[1]:null}],
      meanC,output:i&&!request.selectedNodeId?{ruleVersion:'V3',groupId:'G1',meanC,
        targets:[{id:foreign?'other':'A',bindingRevision:'7'}]}:null
    }))};
}

async function open(page,batch=null){
  const state={writes:[],foreign:false,truncated:true,previews:[]};
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',async route=>{
    const req=route.request(),path=new URL(req.url()).pathname;
    if(req.method()!=='GET')state.writes.push(path.split('/').at(-1));
    const send=json=>route.fulfill({json});
    if(path.endsWith('/operator-access'))return send({actorId:'writer',spaceId:'plant-a',upload:false,manage:false,graphWrite:true});
    if(batch && path.endsWith('/assets'))return batch.denied?route.fulfill({status:403,json:{code:'FORBIDDEN'}}):send(batch.data);
    if(batch && path.endsWith('/acquisition/catalog'))return send(batch.catalog);
    if(batch && path.endsWith('/scenario-templates'))return send({spaceId:'plant-a',items:batch.items});
    if(batch && path.endsWith('/assets/bindings')){
      const {id,expectedRevision,businessPointId,...binding}=req.postDataJSON();
      expect([id,expectedRevision,businessPointId]).toEqual(['P061','2','P061.outlet']);
      const asset=batch.data.assets.find(a=>a.assetId===id);
      asset.revision='3';
      if(!batch.mismatch)asset.points[1].binding={...binding,bindingRevision:'1'};
      return send({spaceId:'plant-a',id,revision:'3'});
    }
    if(batch && path.endsWith('/assets/groups')){
      const {id,expectedRevision,members}=req.postDataJSON();
      expect(expectedRevision).toBe('0');
      batch.sent.push(id);
      if(batch.fail===id)return route.fulfill({status:409,json:{code:'ASSET_REVISION_CONFLICT'}});
      batch.data.groups.push({groupId:id,revision:'1',members,snapshots:[]});
      if(batch.lost===id)return route.abort();
      return send({spaceId:'plant-a',id,revision:'1'});
    }
    if(path.endsWith('/catalog'))return send({items:catalog,nextAfter:null});
    const title='机组实时均温（固定样本）';
    if(path.endsWith('/graph-directory'))return send({items:[{graphId,title,revision,analysisState:'VALID'}],nextAfter:null});
    if(path.endsWith('/graphs/'+graphId))return send({graphId,revision,title,graphJson:JSON.stringify(graph),
      ...(batch?{templateSource:{templateId:'temperature',templateRevision:'1'}}:{}),
      editorStateJson:'{}',analysis:analysis(graph)});
    if(path.endsWith('/point-rules/'+graphId))return send({graphId,controlRevision:'0',ownerEpoch:'0',
      actions:[],instance:'IDLE',published:null,run:null,reason:null});
    if(path.endsWith('/point-trial')){
      const body=req.postDataJSON();
      expect(body).toMatchObject({graphRevision:revision,planFingerprint:digest});
      return send(pointResult(body,state.foreign));
    }
    if(path.endsWith('/plan-preview')){
      const body=req.postDataJSON(),changed=JSON.parse(body.graphJson);
      state.previews.push(changed);
      return send({graphId,revision,saveId:body.saveId,inputFingerprint:digest,analysis:analysis(changed)});
    }
    if(path.endsWith('/contract-report'))return send({graphId,revision,status:'VALID',snapshotDigest:digest,
      planFingerprint:digest,planEvidence:'FROZEN_PLAN',bindings:analysis(graph).nodes,diagnostics:[]});
    const session={sessionId:'sample-session',requestId:'sample-request',graphId,graphRevision:revision,phase:'COMPLETED',
      snapshotDigest:digest,planFingerprint:digest,fixtureDigest:digest,specDigest:digest,selectedNodeId:null,
      version:7,driverCursor:5,operationId:'trial-operation',runScope:'trial-only',releaseState:'RELEASED'};
    if(path.endsWith('/debug-sessions/sample-session'))return send(session);
    if(path.endsWith('/sample-session/report'))return send({session,execution:'COMPLETED',assertionStatus:'PASSED',
      businessCompleteness:'COMPLETE',captureCompleteness:'COMPLETE',totalEffects:1,truncated:state.truncated,
      effects:[{effectId:'trial-effect',nodeId:'output',trigger:'DATA',eventPayload:'{"meanC":25}'}],
      assertions:[{recordKind:'result',entity:'G1',field:'meanC',expectedOccurrences:1,observedOccurrences:1,status:'PASSED'}],
      evidence:{admitted:4,settled:4,committedFrames:4,confirmedFrames:4,heldReferences:0,releasedReferences:4},limitations:[]});
    return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
  });
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('plant-a');
  await page.getByLabel('测试访问凭据').fill('T'.repeat(40));
  await button(page,'连接工作台').click();
  await button(page,'规则编排').click();
  await page.locator('.rule-row').click();
  await button(page,'业务配置').click();
  return state;
}

test('同一修订双向编辑、计划与报告过期，试算不发送正式命令',async({page})=>{
  await page.setViewportSize({width:1440,height:980});
  const state=await open(page);
  const form=page.getByRole('region',{name:'业务配置与试算'});
  await expect(form).toContainText('分母 2');
  await button(page,'隔离试算').click();
  const dialog=page.getByRole('dialog'),report=page.getByTestId('trial-report');
  await button(dialog,'开始试算').click();
  await expect(report.getByRole('status')).toContainText('样本断言通过');
  await expect(report).toContainText('拟输出 3 次');
  await shot(dialog,'temperature-report');
  await dialog.getByLabel('逐条预期').fill('无,25,31,35');
  await expect(report).toHaveCount(0);
  await button(dialog,'开始试算').click();
  await expect(report.getByRole('status')).toContainText('预期不符');
  await button(dialog,'关闭').click();
  await expect(form.locator('summary')).toContainText('预期不符');
  await button(page,'隔离试算').click();
  await dialog.getByLabel('逐条预期').fill('无,25,30,35');
  await dialog.getByLabel('执行范围').selectOption('mean');
  await button(dialog,'开始试算').click();
  await expect(report).toContainText('仅覆盖至集合均值');
  await expect(report).not.toContainText('拟输出');
  await expect(form.locator('summary')).toContainText('仅覆盖所选节点');
  await dialog.getByLabel('执行范围').selectOption('');
  state.foreign=true;
  await button(dialog,'开始试算').click();
  await expect(dialog.getByRole('alert')).toContainText('已拒绝使用');
  state.foreign=false;
  await button(dialog,'开始试算').click();
  await expect(report.getByRole('status')).toContainText('样本断言通过');
  await button(dialog,'关闭').click();
  await expect(form.locator('summary')).toContainText('本修订整图样本已核对');
  await form.locator('summary').click();
  await expect(button(form,'创建模板草稿')).toHaveCount(0);
  const saveTemplate=button(page,'另存为模板草稿');
  await expect(saveTemplate).toBeEnabled();
  await shot(form,'form-saved');
  // 本地断言不能代替服务端整图审阅。审阅缺失时保留本页报告，但不能提交模板。
  const review=page.waitForRequest(req=>req.method()==='GET'&&req.url().endsWith(
    '/graphs/'+graphId+'/revisions/'+revision+'/scenario-template-review'));
  await saveTemplate.click();
  await review;
  const authoring=page.getByRole('dialog',{name:'另存为模板草稿'});
  await expect(authoring.getByRole('alert')).toContainText('未找到另存审阅接口');
  await expect(button(authoring,'确认另存模板草稿')).toHaveCount(0);
  await button(authoring,'关闭').click();
  await expect(form.locator('summary')).toContainText('本修订整图样本已核对');
  await button(form,'画布定位 成员关联').click();
  const seconds=form.getByLabel('采样时效'),canvas=page.getByLabel('有效期（秒）',{exact:true});
  await seconds.fill('12');
  await seconds.press('Tab');
  await expect(canvas).toHaveValue('12');
  await expect(form).toContainText('报告已失效');
  await expect(saveTemplate).toBeDisabled();
  await expect(button(page,'隔离试算')).toHaveCount(0);
  await canvas.fill('9');
  await canvas.press('Tab');
  await expect(seconds).toHaveValue('9');
  await expect(form).toContainText('修订 7 · 本地 2');
  await expect.poll(()=>state.previews.length).toBeGreaterThan(0);
  await expect(page.getByTestId('point-preview')).toContainText('9 秒');
  await expect(saveTemplate).toBeDisabled();
  expect(state.previews.at(-1).edges).toEqual(graph.edges);
  await shot(form,'form-changed');
  await button(page,'撤销').click();
  await expect(seconds).toHaveValue('12');
  await expect(form).toContainText('报告已失效');
  expect(state.writes.filter(path=>path!=='plan-preview')).toEqual(Array(5).fill('point-trial'));
});

test('隔离调试对截断回执收紧结论，重新查证后只交接当前整图摘要',async({page})=>{
  const state=await open(page);
  await button(page,'调试规则').click();
  await page.getByLabel('查回标识').fill('sample-session');
  await button(page,'查回调试').click();
  await button(page,'查看调试报告').click();
  const report=page.getByRole('region',{name:'调试报告'});
  await expect(report).toContainText('证据不足');
  await expect(report).not.toContainText('通过');
  await shot(report,'debug-truncated');
  state.truncated=false;
  await button(page,'查看调试报告').click();
  await expect(report).toContainText('样本断言通过');
  await button(page,'规则编排').click();
  const form=page.getByRole('region',{name:'业务配置与试算'});
  await expect(form).toContainText('样本断言通过');
  await expect(form).toContainText('sample-session');
  expect(state.writes).toEqual([]);
});

test('窄屏可核对成员与表单，未设预期、缺少步骤和改样本都不能沿用结论',async({page})=>{
  await page.setViewportSize({width:390,height:844});
  const state=await open(page);
  const form=page.getByRole('region',{name:'业务配置与试算'});
  await expect(form).toContainText('分母 2');
  expect(await form.evaluate(el=>el.scrollWidth<=el.clientWidth)).toBe(true);
  await button(page,'隔离试算').click();
  const dialog=page.getByRole('dialog'),report=page.getByTestId('trial-report');
  await dialog.getByLabel('逐条预期').fill('25');
  await button(dialog,'开始试算').click();
  await expect(dialog.getByRole('alert')).toContainText('每条报文');
  await dialog.getByLabel('逐条预期').fill('');
  await button(dialog,'开始试算').click();
  await expect(report.getByRole('status')).toContainText('未设预期');
  expect(await dialog.evaluate(el=>el.scrollWidth<=el.clientWidth)).toBe(true);
  await dialog.locator('summary').first().click();
  await dialog.locator('textarea').fill('{"deviceId":"D1"}');
  await expect(report).toHaveCount(0);
  await button(dialog,'关闭').click();
  await expect(form).toContainText('尚未试算');
  expect(state.writes).toEqual(['point-trial']);
});

async function batchOpen(page) {
  const batch={...pumps(),items:templates(),sent:[]};
  const state=await open(page,batch);
  await button(page,'批量应用').click();
  const box=page.getByRole('dialog');
  for(const name of ['G1','G2'])await box.getByLabel(name+' ·').check();
  await expect(box.locator('.summary')).toContainText('98 台符合');
  return {batch,state,box};
}
async function repairOutlet(box) {
  await button(box,'快捷补绑').click();
  await expect(box).toContainText('D061.outlet → P061.outlet');
  await box.getByLabel(/确认此设备字段用于/).check();
  await button(box,'确认绑定').click();
}

test('百泵补绑与扩围分开确认，按组失败后仅提交未确认组，回执丢失只查证',async({page})=>{
  await page.setViewportSize({width:1440,height:1000});
  const {batch,state,box}=await batchOpen(page);
  await expect(button(box,'核对 1 份方案')).toBeDisabled();
  await button(box,'排除 P061').click();
  await button(box,'排除 P062').click();
  await button(box,'核对 1 份方案').click();
  await expect(box).toContainText('生产 98 台 · 196 项绑定');
  await button(box,'确认范围并写入草稿').click();
  await button(page,'批量应用').click();
  await repairOutlet(box);
  await expect(box.locator('.summary')).toContainText('99 台符合');
  await expect(button(box,'核对 1 份方案')).toBeDisabled();
  await button(box,'排除 P062').click();
  await box.getByLabel('G2 机组周期').selectOption('20');
  await box.getByLabel('筛选泵').fill('P061');
  const period=box.getByLabel('P061 周期');
  await period.selectOption('30');
  await expect(box).toContainText('30 秒 · 单泵覆盖');
  await period.selectOption('');
  await expect(box).toContainText('20 秒 · 机组继承');
  await period.selectOption('default');
  await expect(box).toContainText('15 秒 · 恢复默认');
  await period.selectOption('30');
  await box.getByLabel('筛选泵').fill('P06');
  await box.getByLabel('按机组拆分').check();
  await shot(box,'inheritance');
  await button(box,'核对 2 份方案').click();
  await expect(box).toContainText('新增 1 台');
  await expect(box).toContainText('生产 99 台 · 198 项绑定');
  await box.getByLabel('生产组 ID 前缀').fill('prod');
  batch.fail='prod-G2';
  await box.getByRole('checkbox').check();
  await button(box,'创建 2 个生产组').click();
  await expect(box).toContainText('已确认 1 / 2 组');
  await shot(box,'partial');
  batch.fail=null;
  await box.getByLabel('prod-G2 更换组 ID').fill('recovered-G2');
  batch.lost='recovered-G2';
  await box.getByRole('checkbox').check();
  await button(box,'创建 1 个生产组').click();
  await button(box,'查证原机组').click();
  await expect(box).toContainText('已确认 2 / 2 组');
  await button(box,'确认范围并写入草稿').click();
  await expect(page.getByText(/压差方案 · 99 台/)).toBeVisible();
  expect(batch.sent).toEqual(['prod-G1','prod-G2','recovered-G2']);
  expect(batch.data.groups.map(g=>g.members.length)).toEqual([60,40,60,39]);
  expect(state.writes.filter(w=>w!=='plan-preview')).toEqual(['bindings','groups','groups','groups']);
});

test('手机预检回读不符不能扩围，失权清空目录',async({page})=>{
  await page.setViewportSize({width:390,height:844});
  const {batch,box}=await batchOpen(page);
  await shot(page,'mobile');
  expect(await box.evaluate(d=>d.scrollWidth<=d.clientWidth)).toBe(true);
  batch.mismatch=true;
  await repairOutlet(box);
  await expect(box.getByRole('alert')).toContainText('补绑未确认');
  await expect(button(box,'核对 1 份方案')).toHaveCount(0);
  batch.denied=true;
  await button(box,'重新预检').click();
  await expect(box.getByRole('alert')).toContainText('权限已失效');
  await expect(box).not.toContainText('P061');
});

test('重新确认前成员已变，不写入旧范围',async({page})=>{
  const {batch,box}=await batchOpen(page);
  await button(box,'排除 P061').click();
  await button(box,'排除 P062').click();
  await button(box,'核对 1 份方案').click();
  batch.data.groups[0].members.pop();
  await button(box,'确认范围并写入草稿').click();
  await expect(box.getByRole('alert')).toContainText('重新预检');
  expect(batch.sent).toEqual([]);
});

test('三方冲突保留现场字段，应用新版更新同一表单并支持撤销，停用后拒绝套用',async({page})=>{
  const batch={items:templates()};
  const state=await open(page,batch);
  const validity=page.getByRole('region',{name:'业务配置与试算'}).getByLabel('采样时效（秒）');
  await validity.fill('20');
  await validity.press('Tab');
  await button(page,'模板升级').click();
  const box=page.getByRole('dialog');
  await expect(box).toContainText('参数冲突');
  await expect.poll(()=>state.previews.at(-1)?.nodes.find(n=>n.nodeId==='associate').configJson).toContain('20000');
  await expect(button(box,'应用到当前草稿')).toBeDisabled();
  await box.getByLabel('采用新版默认').check();
  await shot(box,'conflict');
  await button(box,'应用到当前草稿').click();
  await expect(validity).toHaveValue('30');
  await expect.poll(()=>state.previews.at(-1)?.nodes.find(n=>n.nodeId==='associate').configJson).toContain('30000');
  await button(page,'撤销').click();
  await expect(validity).toHaveValue('20');
  await button(page,'模板升级').click();
  await box.getByLabel('保留当前值').check();
  batch.items[0].state='DISABLED';
  await button(box,'应用到当前草稿').click();
  await expect(box.getByRole('alert')).toContainText('停用');
  await expect(validity).toHaveValue('20');
});
