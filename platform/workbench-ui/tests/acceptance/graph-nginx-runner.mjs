import {chromium,expect} from '@playwright/test';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
import {editBeforeSaveResponse} from './graph-save-response.mjs';
import {verifyPluginRequests} from './plugin-request-audit.mjs';

const config=JSON.parse(await readFile(process.argv[2],'utf8'));
const facts={scope:'real-Chrome-Nginx-graph-two-services-MySQL-MinIO',steps:[],sessions:[],catalogReadRetries:[]};
const workbench=`/api/workbench/spaces/${config.spaceId}`;
const requests=[],sessionResponses=[];
let browser,stage='open-saved-rule';
try{
  browser=await chromium.launch({channel:'chrome',headless:true});
  const context=await browser.newContext({viewport:{width:1440,height:1080}});
  const page=await context.newPage();
  page.on('request',request=>{if(new URL(request.url()).origin===config.pluginOrigin)requests.push(request);});
  page.on('response',response=>{
    if(response.request().method()==='POST'&&new URL(response.url()).pathname===workbench+'/preview-sessions')
      sessionResponses.push(response.json().then(session=>facts.sessions.push(session.sessionId)));
  });
  async function openRule(revision,target=page){
    await target.goto(config.managementOrigin);
    await target.getByLabel('空间 ID').fill(config.spaceId);
    await target.getByLabel('测试访问凭据').fill(config.userToken);
    const connect=target.getByRole('button',{name:'连接工作台',exact:true});
    const graph=target.getByRole('button',{name:'规则编排',exact:true});
    const connectionError=target.getByText(/^连接未完成：/);
    const retryCodes=new Set(['RESULT_UNKNOWN','PERSISTENCE_RESULT_UNKNOWN','PACKAGE_SERVICE_UNAVAILABLE']);
    await connect.click();
    await expect(graph.or(connectionError).first()).toBeVisible({timeout:30000});
    if(await connectionError.isVisible()){
      const code=(await connectionError.innerText()).replace('连接未完成：','');
      assert.ok(retryCodes.has(code),'unexpected workbench connection response: '+code);
      // 连接操作只读同一目录，遇到结果未知允许原凭据下重读一次。
      facts.catalogReadRetries.push(code);
      await connect.click();
    }
    await graph.click();
    if(await target.getByRole('button',{name:'切换 / 新建'}).isVisible())
      await target.getByRole('button',{name:'切换 / 新建'}).click();
    await target.getByLabel('规则 ID',{exact:true}).fill(config.graphId);
    await target.getByRole('button',{name:'打开规则',exact:true}).click();
    await expect(target.getByTestId('graph-revision')).toHaveText('修订 '+revision);
  }
  async function configure(index,role){
    await page.getByTestId('graph-node').nth(index).getByRole('button',{name:'配置',exact:true}).click();
    const frame=page.frameLocator('iframe[title="算子配置页面"]');
    const apply=page.getByRole('button',{name:'应用到节点',exact:true});
    await expect(apply).toBeEnabled({timeout:25000});
    await frame.getByLabel('节点角色').selectOption(role);
    await frame.getByRole('button',{name:'应用修改',exact:true}).click();
    await frame.getByRole('button',{name:'校验配置',exact:true}).click();
    await expect(frame.locator('#result')).toHaveText('VALID');
    await apply.click();
    await expect(page.getByRole('dialog',{name:'节点配置'})).toHaveCount(0);
  }
  await openRule('3');
  facts.steps.push(stage);
  stage='canvas-move';
  const source=page.getByTestId('graph-node').first();
  const handle=source.locator('.graph-node-handle');
  const start=await handle.boundingBox();
  await page.mouse.move(start.x+12,start.y+10);
  await page.mouse.down();await page.mouse.move(start.x+45,start.y+27,{steps:5});await page.mouse.up();
  const moved=await source.evaluate(node=>({left:node.style.left,top:node.style.top}));
  assert.deepEqual(moved,{left:'63px',top:'55px'});facts.steps.push(stage);
  stage='restore-port-on-existing-edge';
  await configure(1,'operator');
  await page.getByRole('button',{name:'预览计划',exact:true}).click();
  await expect(page.getByText('3 个执行阶段 · 2 条阶段交换',{exact:true})).toBeVisible({timeout:35000});
  // 真实解析结果必须含输入、输出契约；仅凭计划状态无法证明浏览器拿到了端口投影。
  const guided=page.locator('.graph-port small');
  await expect(guided).toHaveCount(6);
  facts.guidedPorts=await guided.count();
  const originalEdgeLabels=await page.getByTestId('graph-edge').locator('span:first-child').allTextContents();
  facts.steps.push(stage);
  stage='updated-port-keeps-invalid-edge';
  await configure(1,'source');
  await page.getByRole('button',{name:'预览计划',exact:true}).click();
  await expect(page.getByTestId('graph-analysis-status')).toHaveText('需修复',{timeout:35000});
  await expect(page.getByTestId('graph-edge')).toHaveCount(3);
  await expect(page.getByTestId('graph-edge').filter({hasText:'端口已变化'})).toHaveCount(1);
  facts.steps.push(stage);
  stage='invalid-edge-saved-and-reopened';
  const title=page.getByLabel('规则名称',{exact:true});
  const originalTitle=await title.inputValue();
  facts.lateSave=await editBeforeSaveResponse(page,{submittedTitle:originalTitle,localTitle:'原保存回执返回前的本地修改',
    baseRevision:'3',resultRevision:'4'});
  await page.getByRole('button',{name:'切换 / 新建'}).click();
  await page.getByRole('button',{name:'放弃修改并打开',exact:true}).click();
  await expect(title).toHaveValue(facts.lateSave.submittedTitle);
  await expect(page.getByTestId('graph-analysis-status')).toHaveText('需修复');
  await expect(page.getByTestId('graph-edge')).toHaveCount(3);
  await expect(page.getByTestId('graph-edge').filter({hasText:'端口已变化'})).toHaveCount(1);
  facts.steps.push(stage);
  const second=await context.newPage();
  await openRule('4',second);
  await second.getByLabel('规则名称',{exact:true}).fill('第二窗口修改');
  await second.reload();
  await second.getByLabel('测试访问凭据').fill(config.userToken);
  await second.getByRole('button',{name:'连接工作台',exact:true}).click();
  await second.getByRole('button',{name:'恢复本地草稿'}).click();
  await expect(second.getByLabel('规则名称',{exact:true})).toHaveValue('第二窗口修改');
  await expect(second.getByTestId('graph-revision')).toHaveText('修订 4');
  facts.localRecovery={base:'4',reauthenticated:true,localTitleRetained:true};
  const homeVideo=process.env.HOME_GRAPH_VIDEO;
  const homeButton=name=>second.getByRole('button',{name,exact:true});
  let homeNode;
  if(homeVideo){
    stage='home-return';
    const node=second.getByTestId('graph-node').nth(1);
    homeNode=await node.getAttribute('data-node-id');
    await node.locator('.graph-node-handle').click();
    // 只在隔离夹具完成认证后采集，录制期间不打开配置页。
    await second.screencast.start({path:homeVideo,size:{width:1440,height:1080}});
    await homeButton('首页').click();
    await expect(second.locator('.draft')).toContainText('修订 4');
    await second.screenshot({path:homeVideo+'.png'});
    await homeButton('定位节点').click();
    await expect(second.locator('.graph-node-selected')).toHaveAttribute('data-node-id',homeNode);
    await expect(second.getByLabel('规则名称',{exact:true})).toHaveValue('第二窗口修改');
    await homeButton('返回').click();
    await expect(homeButton('定位节点')).toBeVisible();
    await homeButton('定位节点').click();
    await expect(node.locator('.graph-node-handle')).toBeFocused();
    await second.screencast.stop();
    facts.home={node:homeNode,base:'4',returned:true};
  }
  await page.bringToFront();

  stage='repair-with-bundled-page-and-preview';
  await configure(1,'operator');
  await configure(2,'operator');
  await page.getByRole('button',{name:'预览计划',exact:true}).click();
  await expect(page.getByText('3 个执行阶段 · 2 条阶段交换',{exact:true})).toBeVisible({timeout:35000});
  await expect(page.getByTestId('graph-edge')).toHaveCount(3);
  await expect(page.getByTestId('graph-edge').filter({hasText:'端口已变化'})).toHaveCount(0);
  assert.deepEqual(await page.getByTestId('graph-edge').locator('span:first-child').allTextContents(),originalEdgeLabels);
  facts.steps.push(stage);

  stage='lost-save-receipt-recovered';
  let writes=0;
  await page.route('**/graphs/*/saves',async route=>{
    writes++;
    const response=await route.fetch({timeout:55000});
    try{
      assert.equal(response.status(),200);
      const receipt=await response.json();assert.equal(receipt.phase,'COMMITTED');
      facts.saveId=receipt.saveId;facts.savedRevision=receipt.resultRevision;
    }finally{await response.dispose();await route.abort('failed');}
  });
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();
  await expect(page.getByText('保存结果待确认',{exact:true})).toBeVisible({timeout:55000});
  const query=page.waitForResponse(r=>r.url().endsWith('/graph-save-requests/'+facts.saveId)&&r.request().method()==='GET');
  await page.getByRole('button',{name:'查询原保存',exact:true}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 5');
  const receipt=await (await query).json();
  assert.equal(receipt.phase,'COMMITTED');
  assert.equal(receipt.saveId,facts.saveId);
  facts.originalSave={writes,method:'GET',resultRevision:receipt.resultRevision};
  assert.equal(writes,1);facts.steps.push(stage);facts.saveCalls=writes;
  await page.unroute('**/graphs/*/saves');

  stage='second-window-stale-save';
  await second.getByRole('button',{name:'保存草稿',exact:true}).click();
  await expect(second.getByText('保存未提交，服务端已有更新的修订。',{exact:true})).toBeVisible({timeout:45000});
  await expect(second.getByLabel('规则名称',{exact:true})).toHaveValue('第二窗口修改');
  await expect(second.getByTestId('graph-revision')).toHaveText('修订 4');
  await second.getByRole('button',{name:/对比修订/}).click();
  await expect(second.getByRole('table',{name:'修订差异'})).toContainText('第二窗口修改');
  await expect(second.getByRole('button',{name:'保存草稿'})).toBeDisabled();
  await expect(second.getByRole('table',{name:'修订差异'})).toContainText('原修订 5');
  facts.conflict={base:'4',server:'5',diffVisible:true,saveDisabled:true};
  if(homeVideo){
    stage='home-conflict';
    await second.screencast.start({path:homeVideo+'.conflict.webm',size:{width:1440,height:1080}});
    await homeButton('首页').click();
    await expect(second.locator('.draft')).toContainText('服务端已更新至修订 5');
    await homeButton('比较修订').click();
    await expect(second.getByRole('table',{name:'修订差异'})).toContainText('第二窗口修改');
    await expect(second.getByTestId('graph-revision')).toHaveText('修订 4');
    await expect(homeButton('保存草稿')).toBeDisabled();
    await second.screencast.stop();
    facts.home.compared='5';
  }
  await second.close();facts.steps.push(stage);

  stage='stored-plan-reopened';
  await openRule('5');
  await expect(page.getByText('3 个执行阶段 · 2 条阶段交换',{exact:true})).toBeVisible();
  assert.deepEqual(await source.evaluate(node=>({left:node.style.left,top:node.style.top})),moved);
  await expect(guided).toHaveCount(6);
  facts.reopenedPorts=await guided.count();
  facts.persistedLayout=moved;
  facts.steps.push(stage);

  stage='unadmitted-config-keeps-saved-baseline';
  await page.getByTestId('graph-node').nth(1).locator('.graph-node-handle').click();
  await page.getByText('高级设置',{exact:true}).click();
  const configText=page.getByLabel('配置 JSON',{exact:true});
  const validConfig=await configText.inputValue();
  const invalidConfig=JSON.stringify({role:'clean'});
  assert.notEqual(validConfig,invalidConfig);
  await configText.fill(invalidConfig);
  await configText.blur();
  const denied=page.waitForResponse(response=>response.request().method()==='POST'
    &&new URL(response.url()).pathname===workbench+'/graphs/'+config.graphId+'/saves');
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();
  const rejection=await denied;
  assert.equal(rejection.status(),422);
  assert.equal((await rejection.json()).code,'GRAPH_CONFIGURATION_NOT_ADMITTED');
  await expect(page.getByText('本次配置未保存。当前编辑仍保留，可用校验预览定位需要修复的配置。',{exact:true})).toBeVisible();
  await expect(configText).toHaveValue(invalidConfig);
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 5');
  await page.getByRole('button',{name:'预览计划',exact:true}).click();
  await expect(page.getByTestId('graph-analysis-status')).toHaveText('需修复',{timeout:35000});
  await expect(page.getByText('PLANNING_CONFIG_SCHEMA_REJECTED',{exact:false}).first()).toBeVisible();
  await page.getByRole('button',{name:'切换 / 新建'}).click();
  await page.getByRole('button',{name:'放弃修改并打开',exact:true}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 5');
  await page.getByTestId('graph-node').nth(1).locator('.graph-node-handle').click();
  if(!await configText.isVisible())await page.getByText('高级设置',{exact:true}).click();
  await expect(configText).toHaveValue(validConfig);
  await expect(page.getByText('3 个执行阶段 · 2 条阶段交换',{exact:true})).toBeVisible();
  facts.configurationSaveRejected={httpStatus:422,baseRevision:'5',localEditRetained:true,savedConfigurationUnchanged:true};
  await page.screenshot({path:config.screenshotFile,fullPage:true});
  facts.steps.push(stage);
  await Promise.all(sessionResponses);assert.equal(facts.sessions.length,4);
  for(const session of facts.sessions){
    await expect(async()=>{
      const result=await page.request.get(config.managementOrigin+workbench+'/preview-sessions/'+session,
        {headers:{Authorization:`Bearer ${config.userToken}`}});
      try{assert.equal((await result.json()).phase,'CLOSED');}finally{await result.dispose();}
    }).toPass({timeout:20000});
  }
  facts.pluginRequestsWithCompleteHeaders=await verifyPluginRequests(requests);
  facts.browserVersion=browser.version();facts.complete=true;
}catch(error){
  facts.complete=false;facts.failedStage=stage;facts.failureType=error.name;
  await writeFile(config.privateFailureFile,String(error.stack));
  process.exitCode=1;
}finally{
  await browser?.close();
  await writeFile(config.evidenceFile,JSON.stringify(facts,null,2));
  console.log(JSON.stringify({complete:facts.complete,stage}));
}
