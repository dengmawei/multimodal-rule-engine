import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir} from 'node:fs/promises';

const token='W'.repeat(40),digest='sha256:'+'a'.repeat(64);
const views=['首页','数据接入','业务资产','算子管理','规则编排','运行监控'];
const evidence=process.env.WORKSPACE_EVIDENCE;
const direct='?space=plant-A&view=graph&graph=thermal&revision=7&node=mean';
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const selected=page=>page.locator('.graph-node-selected');
let vite,origin;

test.beforeAll(async()=>{
  vite=await createServer({base:'/factory/',server:{host:'127.0.0.1',port:0}});
  await vite.listen();
  origin='http://127.0.0.1:'+vite.httpServer.address().port+'/factory/';
  if(evidence)await mkdir(evidence,{recursive:true});
});
test.afterAll(async()=>{await vite?.close();});

function snapshot(space){
  const graphId='thermal',revision='7',title='驱动端温度 · '+space;
  const nodes=['source','mean','result'].map((nodeId,i)=>({
    nodeId,packageDigest:'sha256:'+String(i+1).repeat(64),catalogGeneration:'1',
    operatorType:['采集温度','一分钟均值','记录结果'][i],configJson:'{}'
  }));
  const edges=nodes.slice(1).map(({nodeId},i)=>({edgeId:'line'+i,
    from:{nodeId:nodes[i].nodeId,portId:'out'},to:{nodeId,portId:'in'}}));
  const input={direction:'INPUT',portId:'in'},output={direction:'OUTPUT',portId:'out'};
  const analysis={status:'VALID',diagnostics:[],plan:{
    graphFingerprint:digest,planningInputFingerprint:digest,planFingerprint:digest,stages:[],exchanges:[]},
    nodes:nodes.map((node,i)=>({...node,validationAttempt:'checked',normalizedConfigJson:'{}',
      ports:[[output],[input,output],[input]][i]}))};
  return {graphId,revision,title,analysis,graphJson:JSON.stringify({nodes,edges}),editorStateJson:'{}'};
}

async function fixture(page){
  const state={status:200,write:true,graphStatus:200,queries:[],errors:[]};
  page.on('pageerror',error=>state.errors.push(error.message));
  await page.route(origin+'workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://localhost:59999'}}));
  await page.route(origin+'api/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const space=path.split('/spaces/')[1]?.split('/')[0];
    expect(request.headers().authorization).toBe('Bearer '+token);
    const graph=snapshot(space);
    const ok=json=>route.fulfill({json});
    const reject=status=>route.fulfill({status,json:{code:status===401?'UNAUTHENTICATED':'FORBIDDEN'}});
    if(path.endsWith('operator-access'))return state.status!==200?reject(state.status):
      ok({spaceId:space,actorId:'operator',upload:false,manage:false,graphWrite:state.write});
    state.queries.push(path);
    if(path.endsWith('/acquisition/topics'))return ok({topics:['pump-temperature']});
    if(path.endsWith('/acquisition/source'))return ok({topic:'pump-temperature',clusterId:'lab',topicId:'temperature-input',
      sourceInstanceId:'kafka.lab.temperature-input',partitions:[0]});
    if(path.endsWith('/catalog'))return ok({items:JSON.parse(graph.graphJson).nodes.map(node=>({
      operationId:node.nodeId,packageDigest:node.packageDigest,state:'AVAILABLE',catalogGeneration:'1',
      packageId:node.nodeId,packageVersion:'1.0',operatorType:node.operatorType,displayName:node.operatorType
    })),nextAfter:null});
    if(path.endsWith('/graph-directory'))return ok({items:[{graphId:graph.graphId,title:graph.title,
      revision:graph.revision,analysisState:'VALID'}],nextAfter:null});
    if(path.endsWith('/graphs/thermal'))return state.graphStatus===200?ok(graph):reject(state.graphStatus);
    return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
  });
  return state;
}
async function login(page){
  await expect(page.locator('#credential')).toHaveValue('');
  await page.locator('#credential').fill(token);
  await button(page,'连接工作台').click();
}
async function capture(page,name){
  if(evidence)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}
async function visibleControl(locator){
  await expect(locator).toBeInViewport({ratio:0.95});
  expect(await locator.evaluate(el=>{
    const rect=el.getBoundingClientRect();
    return el.contains(document.elementFromPoint(rect.x+rect.width/2,rect.y+rect.height/2));
  })).toBe(true);
}

test('六入口、三类布局、主题密度、键盘焦点与带前缀的刷新返回',async({browser})=>{
  const viewport={width:1440,height:900};
  const context=await browser.newContext({viewport,...(evidence?{recordVideo:{dir:evidence,size:viewport}}:{})});
  const page=await context.newPage();
  try{
    const state=await fixture(page);
    await page.goto(origin+direct);
    await expect(page.locator('#space')).toHaveValue('plant-A');
    await login(page);
    await expect(selected(page)).toHaveAttribute('data-node-id','mean');
    await expect(selected(page).locator('.graph-node-handle')).toBeFocused();
    for(const [i,title] of views.entries()){
      await button(page,title).click();
      await expect(button(page,title)).toHaveAttribute('aria-current','page');
      if(title==='数据接入'){
        await expect(page.getByText('temperature-input',{exact:true})).toBeVisible();
        await expect(page.getByText('kafka.lab.temperature-input',{exact:true})).toBeVisible();
      }
      await expect(page.locator('#workspace-content')).toHaveAttribute('data-layout',i===0?'home':i===4?'editor':'resources');
      await capture(page,'entry-'+(i+1));
      if(evidence)await page.waitForTimeout(650);
    }
    await button(page,'返回').click();
    await expect(selected(page)).toHaveAttribute('data-node-id','mean');
    await expect(page).toHaveURL(origin+direct);
    for(const [theme,density,label,mode] of [['light','compact','全浅','紧凑'],['dark','standard','全深','标准'],
      ['mixed','compact','浅色管理区与深色画布','紧凑']]){
      await button(page,'外观设置').click();
      await page.getByLabel(label).check();
      await page.getByLabel(mode).check();
      await page.keyboard.press('Escape');
      await expect(button(page,'外观设置')).toBeFocused();
      await expect(page.locator('html')).toHaveAttribute('data-theme',theme);
      await expect(page.locator('html')).toHaveAttribute('data-density',density);
      await capture(page,theme+'-'+density);
      await button(page,'首页').click();
      await button(page,'算子管理').click();
      await page.goBack();
      await page.goBack();
      await expect(page).toHaveURL(origin+direct);
      await expect(selected(page)).toHaveAttribute('data-node-id','mean');
      if(evidence)await page.waitForTimeout(650);
    }
    await button(page,'记录结果').focus();
    await page.keyboard.press('Enter');
    await expect(page).toHaveURL(/node=result$/);
    await page.reload();
    await expect(page.locator('html')).toHaveAttribute('data-density','compact');
    await expect(page.locator('#space')).toHaveValue('plant-A');
    await login(page);
    await expect(selected(page)).toHaveAttribute('data-node-id','result');
    expect(await page.evaluate(()=>[...Object.keys(localStorage),...Object.keys(sessionStorage)].sort()))
      .toEqual([JSON.stringify(['gewu.visits','/factory','plant-A','operator']),'gewu.density','gewu.theme']);
    expect(page.url()).not.toContain(token);
    expect(state.errors).toEqual([]);
  }finally{
    await context.close();
    if(evidence)await page.video().saveAs(evidence+'/navigation.webm');
    if(evidence)await page.video().delete();
  }
});

for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]){
  test('查询、定位、主动作和返回 '+width+'×'+height,async({page})=>{
    await page.setViewportSize({width,height});
    const state=await fixture(page);
    await page.goto(origin+'?space=plant-A&view=graph');
    await login(page);
    await page.getByLabel('查找规则').fill('温度');
    await page.locator('.rule-row').click();
    await button(page,'一分钟均值').click();
    await expect(button(page,'编排画布视图')).toHaveAttribute('aria-pressed','true');
    await expect(page).toHaveURL(origin+direct);
    await button(page,'运行监控').click();
    await expect(page.getByLabel('运行操作 ID')).toBeVisible();
    await button(page,'返回').click();
    await expect(selected(page)).toBeVisible();
    await capture(page,'graph-'+width);
    await visibleControl(button(page,'保存草稿'));
    await visibleControl(selected(page).locator('[data-direction=OUTPUT]'));
    expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(width);
    expect(state.errors).toEqual([]);
  });
}

test('同空间离页后重新读取，晚到的旧目录不能覆盖新页',async({page})=>{
  const state=await fixture(page);
  const started=Promise.withResolvers(),release=Promise.withResolvers();
  let calls=0;
  await page.route('**/graph-directory',async route=>{
    const first=++calls===1;
    if(first){started.resolve();await release.promise;}
    await route.fulfill({json:{items:[{graphId:first?'old':'fresh',title:'同名规则',revision:'7',analysisState:'PARTIAL'}],nextAfter:null}});
  });
  await page.goto(origin+'?space=plant-A&view=graph');
  await login(page);
  await started.promise;
  try{
    await expect(page.locator('.rule-directory')).toContainText('正在读取');
    await page.getByLabel('查找规则').fill('同名');
    await button(page,'首页').click();
    await page.goBack();
    await expect(page.getByLabel('查找规则')).toHaveValue('同名');
    await expect(page.locator('.rule-row')).toContainText('fresh');
  }finally{release.resolve();}
  await page.waitForLoadState('networkidle');
  await expect(page.locator('.rule-row')).toContainText('fresh');
  expect(state.errors).toEqual([]);
});

test('管理记录按安装身份返回，不回退到上一次管理的算子',async({page})=>{
  const state=await fixture(page);
  await page.goto(origin+'?space=plant-A&view=catalog&installation=mean');
  await login(page);
  const title=page.locator('.catalog-manager h3');
  await expect(title).toContainText('一分钟均值');
  await page.getByLabel('搜索算子').fill('采集');
  await button(page,'管理').click();
  await expect(page).toHaveURL(/installation=source/);
  await button(page,'首页').click();
  await button(page,'算子管理').click();
  await page.getByLabel('搜索算子').fill('结果');
  await button(page,'管理').click();
  await expect(title).toContainText('记录结果');
  await page.goBack();
  await page.goBack();
  await expect(title).toContainText('采集温度');
  await expect(page.getByLabel('搜索算子')).toHaveValue('采集');
  expect(state.errors).toEqual([]);
});

test('失权、退出和后退不会重新发起旧查询',async({page})=>{
  const state=await fixture(page);
  await page.goto(origin+direct);
  await login(page);
  await expect(selected(page)).toBeVisible();
  await button(page,'首页').click();
  state.write=false;
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await expect(page.getByRole('alert')).toContainText('空间权限已变更');
  await expect(page.locator('.graph-workbench')).toHaveCount(0);
  await page.goBack();
  await expect(page.locator('#credential')).toHaveValue('');
  await expect(page).toHaveURL(origin);
  await page.locator('#space').fill('plant-A');
  await login(page);
  await button(page,'规则编排').click();
  await expect(button(page,'创建规则')).toBeDisabled();
  await page.locator('.rule-row').click();
  await expect(button(page,'保存草稿')).toBeDisabled();
  await button(page,'退出工作台').click();
  const count=state.queries.length;
  await page.goBack();
  await expect(page.locator('.graph-workbench')).toHaveCount(0);
  await expect(page.locator('#space')).toHaveValue('');
  expect(state.queries).toHaveLength(count);
});

test('授权拒绝、对象拒绝、过期修订及 401 均不显示无权对象',async({page})=>{
  const state=await fixture(page);
  state.status=403;
  await page.goto(origin+direct);
  await login(page);
  await expect(page.getByRole('alert')).toContainText('未获');
  expect(state.queries).toEqual([]);
  state.status=200;state.graphStatus=403;
  await button(page,'连接工作台').click();
  await expect(page.getByRole('alert')).toContainText('无权查看');
  await expect(page.getByTestId('graph-node')).toHaveCount(0);
  state.graphStatus=200;
  await page.goto(origin+direct.replace('revision=7','revision=6'));
  await login(page);
  await expect(page.getByRole('alert')).toContainText('已失效');
  await expect(page.getByTestId('graph-node')).toHaveCount(0);
  state.graphStatus=401;
  await page.locator('.rule-row').click();
  await expect(page.getByRole('alert')).toContainText('已过期');
  await expect(page.locator('.workbench-nav')).toHaveCount(0);
});

test('同名规则跨空间隔离，迟到响应与旧历史项无法覆盖新空间',async({page})=>{
  const state=await fixture(page);
  const waiting=Promise.withResolvers(),release=Promise.withResolvers();
  await page.route('**/plant-A/graphs/thermal',async route=>{
    waiting.resolve();
    await release.promise;
    await route.fulfill({json:snapshot('plant-A')});
  });
  await page.goto(origin+'?space=plant-A&view=home');
  await login(page);
  await button(page,'规则编排').click();
  await page.locator('.rule-row').click();
  await waiting.promise;
  await button(page,'切换空间').click();
  await page.getByLabel('目标空间 ID').fill('plant-B');
  await button(page,'确认切换').click();
  await button(page,'规则编排').click();
  await page.locator('.rule-row').click();
  await expect(page.getByRole('heading',{level:1})).toHaveText('驱动端温度 · plant-B');
  release.resolve();
  await page.goBack();
  await expect(page).toHaveURL(/space=plant-B&view=home/);
  await expect(page.locator('.draft')).toContainText('驱动端温度 · plant-B');
  // 再退一步才会遇到切换前的旧空间历史。
  await page.goBack();
  await expect(page).toHaveURL(/space=plant-B&view=home/);
  await button(page,'打开草稿').click();
  await expect(page.getByRole('heading',{level:1})).toHaveText('驱动端温度 · plant-B');
  await expect(page).toHaveURL(/space=plant-B/);
  expect(state.errors).toEqual([]);
});
