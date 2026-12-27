import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir} from 'node:fs/promises';
import {graphFixture,analysis,catalog,sample} from '../fixtures/graph-ports.mjs';

let vite,origin;
const evidence=process.env.GRAPH_PORTS_EVIDENCE;
test.beforeAll(async()=>{
  if(evidence)await mkdir(evidence,{recursive:true});
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://localhost:'+vite.httpServer.address().port;
});
test.afterAll(async()=>{await vite?.close();});
const button=(root,name)=>root.getByRole('button',{name,exact:true});
const node=(page,id)=>page.locator('[data-node-id="'+id+'"]');
const select=(page,id)=>node(page,id).locator('.graph-node-handle').click();
const time=page=>page.getByRole('form',{name:'分支时间'});
const capture=async(page,name)=>{
  if(evidence)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
};
const {graphId,spaceId}=sample.graph;
const token='P'.repeat(40);

async function setup(page,write=true,progress='VERIFIED_MARKER'){
  const state={graph:graphFixture(),editor:'{}',revision:'8',progress,posts:[],reads:[],write};
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    if(request.headers().authorization!=='Bearer '+token)return send({code:'UNAUTHENTICATED'},401);
    const body=request.postDataJSON();
    if(request.method()==='POST'){
      state.posts.push({path,body});
      if(!state.write)return send({code:'GRAPH_WRITE_FORBIDDEN'},403);
    }
    if(path.endsWith('/operator-access'))return send({actorId:'artist',spaceId,graphWrite:state.write,manage:false,upload:false});
    if(path.endsWith('/catalog'))return send({items:catalog,nextAfter:null});
    if(path.endsWith('/graph-directory'))return send({items:[{graphId,title:sample.title,revision:state.revision,analysisState:'PARTIAL'}],nextAfter:null});
    if(path.endsWith('/graphs/'+graphId)){
      state.reads.push(state.revision);
      return send({graphId,title:sample.title,revision:state.revision,graphJson:JSON.stringify(state.graph),
        editorStateJson:state.editor,analysis:analysis(state.graph,state.progress)});
    }
    if(path.endsWith('/plan-preview')){
      if(state.previewGate)await state.previewGate;
      return send({graphId,revision:body.expectedRevision,saveId:body.saveId,
        inputFingerprint:catalog[1].packageDigest,analysis:analysis(JSON.parse(body.graphJson),state.progress)});
    }
    if(path.endsWith('/saves')){
      if(body.expectedRevision!==state.revision)return send({code:'GRAPH_REVISION_CONFLICT'},409);
      state.editor=body.editorStateJson;
      state.graph=JSON.parse(body.graphJson);
      state.revision=String(Number(state.revision)+1);
      return send({graphId,operationId:'save',saveId:body.saveId,expectedRevision:body.expectedRevision,
        resultRevision:state.revision,phase:'COMMITTED',analysisState:'PARTIAL',reason:null,waitingCode:null});
    }
    return send({code:'NOT_FOUND'},404);
  });
  return state;
}

async function open(page,revision='8'){
  await page.goto(origin+'/?space=demo&view=graph&graph=temperature&revision='+revision+'&node=window');
  await page.getByLabel('空间 ID').fill(spaceId);
  await page.getByLabel('测试访问凭据').fill(token);
  await button(page,'连接工作台').click();
}
test('双输入取时、延迟和完整策略与画布共用修订，保存回读与旧链接核对',async({page})=>{
  await page.setViewportSize({width:1440,height:980});
  const state=await setup(page);
  await open(page);
  const form=time(page),mode=form.getByLabel('结算方式');
  await expect(mode).toHaveValue('NOW');
  await expect(node(page,'points')).toContainText('P101 轴温');
  await expect(node(page,'points')).toContainText('℃');
  await expect(node(page,'window').locator('[data-port-id=D2]')).toContainText('℃');
  await expect(page.locator('.graph-palette')).toContainText('分支时间');
  await button(page,'业务配置视图').click();
  await expect(page.locator('.rule-line.chosen')).toContainText('等权窗口');
  await mode.selectOption('DELAY');
  await form.getByLabel('延迟收集').fill('1500');
  await button(form,'应用分支时间').click();
  await expect(page.locator('.rule-line.chosen')).toContainText('1500 毫秒');
  await expect(mode).toHaveValue('DELAY');
  await form.getByLabel('时间依据').selectOption('FIRST_RECEIPT');
  await expect(mode.locator('option[value=STRICT]')).toBeDisabled();
  await form.getByLabel('时间依据').selectOption('SAMPLE');
  await mode.selectOption('STRICT');
  await form.getByLabel('最长等待').fill('60001');
  await expect(button(form,'应用分支时间')).toBeDisabled();
  await form.getByLabel('最长等待').fill('3000');
  await button(form,'应用分支时间').click();
  await expect(page.locator('.rule-line.chosen')).toContainText('等待可信进度');
  await expect(page.locator('.rule-form .bar')).toContainText('修订 8 · 本地 2');
  await button(page,'编排画布视图').click();
  await expect(mode).toHaveValue('STRICT');
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 9');
  await expect(mode).toHaveValue('STRICT');
  expect(state.reads).toEqual(['8','9']);
  expect(state.posts.filter(p=>p.path.endsWith('/saves'))).toHaveLength(1);
  expect(JSON.parse(state.graph.nodes[1].configJson)).toEqual({windowMillis:10000,validityMillis:15000,
    branchTime:{timeSource:'SAMPLE',policy:'STRICT',waitMillis:'3000'}});
  expect(state.graph.edges).toEqual(graphFixture().edges);
  await open(page,'9');
  await expect(form.getByLabel('最长等待')).toHaveValue('3000');
  await form.evaluate(element=>element.scrollIntoView({block:'center'}));
  await capture(page,'strict');
  await open(page);
  await expect(page.getByRole('alert')).toContainText('链接中的修订或节点已失效');
  await expect(page.getByTestId('graph-node')).toHaveCount(0);
});

test('去掉一台泵立即标记所有下游，保留断线与完整设置，定位原端口并撤销',async({page})=>{
  await page.setViewportSize({width:1440,height:980});
  const state=await setup(page);
  const window=state.graph.nodes[1];
  window.configJson=JSON.stringify({...JSON.parse(window.configJson),branchTime:{policy:'STRICT',timeSource:'SAMPLE',waitMillis:'3000'}});
  await open(page);
  await expect(time(page).getByLabel('结算方式')).toHaveValue('STRICT');
  await select(page,'points');
  await page.getByRole('checkbox',{name:/P102 轴温/}).uncheck();
  let resume;
  state.previewGate=new Promise(resolve=>resume=resolve);
  await button(page,'应用测点').click();
  await expect(node(page,'window')).toContainText('待重检');
  await expect(node(page,'outputs')).toContainText('待重检');
  await expect(page.getByTestId('graph-edge')).toHaveCount(3);
  await select(page,'window');
  await expect(time(page)).toHaveCount(0);
  resume();
  await expect(page.getByTestId('graph-analysis-status')).toHaveText('需修复');
  await expect(node(page,'points')).not.toContainText('P102 轴温');
  await expect(node(page,'points').locator('[data-port-id="D2.temperature"]')).toBeDisabled();
  await expect(node(page,'points').locator('[data-port-id="D2.temperature"]')).toContainText('已移除');
  await expect(time(page).getByLabel('结算方式')).toHaveValue('STRICT');
  await expect(button(time(page),'应用分支时间')).toBeDisabled();
  await expect(time(page)).toContainText('缺少可信进度');
  await page.getByTestId('graph-edge').nth(1).getByRole('button',{name:/定位输入/}).click();
  await expect(node(page,'window').locator('[data-port-id=D2]')).toBeFocused();
  await time(page).evaluate(element=>element.scrollIntoView({block:'center'}));
  await capture(page,'repair');
  await button(page,'撤销').click();
  await expect(time(page).getByLabel('结算方式')).toHaveValue('STRICT');
  await expect(button(time(page),'应用分支时间')).toBeEnabled();
  await expect(page.getByTestId('graph-analysis-status')).toHaveText('待补充');
  expect(state.posts.every(p=>p.path.endsWith('/plan-preview'))).toBe(true);
});

test('只读用户无法编辑，单路无可信进度不能选完整策略，来源定位可返回',async({page})=>{
  await page.setViewportSize({width:390,height:844});
  const state=await setup(page,false,'NONE');
  await open(page);
  const form=time(page);
  await expect(form.getByLabel('结算方式')).toBeDisabled();
  await expect(form.locator('option[value=STRICT]')).toBeDisabled();
  await expect(form).toContainText('无可信进度');
  await button(form,'测点输入 / D2.temperature').click();
  await expect(node(page,'points')).toHaveClass(/graph-node-selected/);
  await expect(button(page,'应用测点')).toBeDisabled();
  await button(page.locator('.downstream'),'定位下游 等权窗口').click();
  await expect(node(page,'window')).toHaveClass(/graph-node-selected/);
  await expect(button(form,'应用分支时间')).toBeDisabled();
  await expect(button(page,'保存草稿')).toBeDisabled();
  expect(await page.evaluate(()=>document.body.scrollWidth<=innerWidth)).toBe(true);
  expect(state.posts).toEqual([]);
});

test('编辑者缺第二路证明时不能选完整策略，手写配置也不能绕过',async({page})=>{
  const state=await setup(page,true,'NONE');
  await open(page);
  const form=time(page);
  await expect(form.getByLabel('结算方式')).toBeEnabled();
  await expect(form.locator('option[value=STRICT]')).toBeDisabled();
  await expect(form).toContainText('缺少可信进度');
  await page.locator('.graph-detail summary').filter({hasText:'高级设置'}).click();
  const json=page.getByLabel('配置 JSON');
  await json.fill(JSON.stringify({branchTime:{policy:'STRICT',timeSource:'SAMPLE',waitMillis:'3000'}}));
  await json.press('Tab');
  await expect(page.locator('.graph-notice')).toContainText('缺少可信进度');
  await expect(json).toHaveValue(state.graph.nodes[1].configJson);
  await expect(button(page,'保存草稿')).toBeDisabled();
  await expect(form.getByLabel('结算方式')).toHaveValue('NOW');
  expect(state.posts).toEqual([]);
});
