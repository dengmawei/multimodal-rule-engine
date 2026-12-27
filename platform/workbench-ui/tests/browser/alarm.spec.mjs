import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir,readFile,writeFile} from 'node:fs/promises';

const evidence=process.env.ALARM_EVIDENCE;
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const panel=page=>page.getByRole('region',{name:'告警与事件统计样本'});
let server,origin;
test.beforeAll(async()=>{
  server=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await server.listen();
  origin='http://127.0.0.1:'+server.httpServer.address().port+'/';
  if(evidence)await mkdir(evidence,{recursive:true});
});
test.afterAll(async()=>{await server?.close();});

// 固定 HTTP 响应只验证画布编辑协议和交互。下游是测试节点，没有模拟运行许可。
const graphId='thermal';
const nodes=['condition.evaluate','condition.route','sample.receiver'].map((operatorType,i)=>({
  operatorType,nodeId:['judge','route','receiver'][i],packageDigest:'sha256:'+String(i+1).repeat(64),
  catalogGeneration:'1',configJson:'{}'
}));
const target={nodeId:'receiver',portId:'in'};
const edges=[
  {edgeId:'branch',from:{nodeId:'judge',portId:'out'},to:{nodeId:'route',portId:'in'}},
  {edgeId:'partial',from:{nodeId:'route',portId:'matched'},to:target}
];
function analysis(graph){
  const wrong=graph.edges[1].from.nodeId==='route';
  const port=(direction,portId,checks=[])=>({portId,direction,fields:direction==='OUTPUT'?[]:undefined,
    guidance:{min:0,max:direction==='OUTPUT'?8:1,kinds:['ROW'],requirements:[],checks}});
  const input=port('INPUT','in');
  const ports=[[port('OUTPUT','out',[{...target,code:'MATCH'}])],
    [input,port('OUTPUT','matched',[{...target,code:'EVENT_INCOMPATIBLE'}])],[input]];
  return {status:wrong?'INVALID':'PARTIAL',nodes:nodes.map((node,i)=>({...node,ports:ports[i],
    validationAttempt:'checked',normalizedConfigJson:'{}'})),diagnostics:wrong?[{severity:'ERROR',
      edgeId:'partial',nodeId:'receiver',portId:'in',code:'INPUT_EVENT_INCOMPATIBLE'}]:[]};
}

async function fixture(page){
  const state={graph:{nodes,edges,terminals:[]},editor:{positions:{}},write:true,revision:'7',previews:[],saves:[],errors:[]};
  page.on('pageerror',error=>state.errors.push(error.message));
  await page.route(origin+'workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://localhost:59999'}}));
  await page.route(origin+'api/**',route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const ok=json=>route.fulfill({json});
    expect(request.headers().authorization).toBe('Bearer '+'T'.repeat(40));
    if(path.endsWith('/operator-access'))return ok({spaceId:'plant',actorId:'sample',upload:false,manage:false,graphWrite:state.write});
    if(path.endsWith('/catalog'))return ok({items:nodes.map(n=>({
      operationId:n.nodeId,packageDigest:n.packageDigest,operatorType:n.operatorType,displayName:n.operatorType,
      packageId:n.nodeId,packageVersion:'1.0',state:'AVAILABLE',selection:'LISTED',catalogGeneration:'1'
    })),nextAfter:null});
    const {revision,graph,editor}=state;
    const title='机组温度';
    if(path.endsWith('/graph-directory'))return ok({items:[{graphId,title,revision,analysisState:analysis(graph).status}],nextAfter:null});
    if(path.endsWith('/graphs/thermal'))return ok({graphId,title,revision,analysis:analysis(graph),
      graphJson:JSON.stringify(graph),editorStateJson:JSON.stringify(editor)});
    if(path.endsWith('/plan-preview')){
      const body=request.postDataJSON(),candidate=JSON.parse(body.graphJson);
      state.previews.push(candidate);
      return ok({graphId,revision,saveId:body.saveId,inputFingerprint:nodes[0].packageDigest,analysis:analysis(candidate)});
    }
    if(path.endsWith('/saves')){
      const body=request.postDataJSON();
      state.saves.push(body);
      expect(state.write).toBe(true);
      expect(body.expectedRevision).toBe(revision);
      state.graph=JSON.parse(body.graphJson);
      state.editor=JSON.parse(body.editorStateJson);
      state.revision=String(Number(revision)+1);
      return ok({graphId,operationId:'save',saveId:body.saveId,expectedRevision:revision,resultRevision:state.revision,
        phase:'COMMITTED',analysisState:analysis(state.graph).status,reason:null,waitingCode:null});
    }
    return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
  });
  return state;
}

async function login(page,revision,node='receiver'){
  await page.goto(origin+'?space=plant&view=graph&graph=thermal&revision='+revision+'&node='+node);
  await page.locator('#credential').fill('T'.repeat(40));
  await button(page,'连接工作台').click();
}
async function open(page,revision='7'){
  await login(page,revision);
  await page.locator('summary').filter({hasText:'告警与事件统计'}).click();
  await expect(panel(page)).toBeVisible();
}
async function capture(page,name){
  if(evidence)await panel(page).screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}

test('中断与恢复回读，显式零秒，重放去重及跨小时明细',async({page,browser})=>{
  const state=await fixture(page);
  await open(page);
  const box=panel(page);
  await expect(box).toContainText('累计开启 90 秒');
  await box.getByText('逐秒变化与事件身份').click();
  await expect(box.getByRole('row').filter({hasText:'150 秒'})).toContainText('取消恢复计时A1 开启');
  await expect(box).toContainText('A1 / E1 触发');
  await expect(box).toContainText('A1 / E2 恢复');
  await capture(page,'timeline');
  await box.getByLabel('触发持续秒数').fill('-1');
  await expect(box.getByRole('alert')).toBeVisible();
  await expect(button(page,'将样本配置写入草稿')).toBeDisabled();
  await box.getByLabel('触发持续秒数').fill('0');
  await box.getByLabel('自动恢复').selectOption('false');
  await box.getByLabel('恢复持续秒数').fill('0');
  await box.getByText('逐秒变化与事件身份').click();
  await expect(box.getByRole('row').filter({hasText:'120 秒'})).toContainText('E2 恢复');
  await expect(box.getByRole('row').filter({hasText:'40 秒'})).toContainText('A1 开启');
  await button(page,'泵事件跨小时统计').click();
  const rows=box.getByRole('table',{name:'跨小时事件统计'}).locator('tbody tr');
  const cells=i=>rows.nth(i).locator('td');
  await expect(cells(0)).toHaveText(['10:00 – 11:00','6','5','3','2','2 D1、D2','2 A2、A3']);
  await expect(cells(1)).toHaveText(['11:00 – 12:00','4','4','1','3','1 D1','0']);
  await expect(cells(2)).toHaveText(['10:00 – 12:00','10','9','4','5','2 D1、D2','0']);
  const original=await rows.allInnerTexts();
  await box.getByText('核对事件与重发明细').click();
  await expect(box.getByText('重发，跳过')).toHaveCount(1);
  await capture(page,'hours');
  await button(page,'整批重放一次').click();
  await expect(cells(0)).toHaveText(['10:00 – 11:00','12','5','3','2','2 D1、D2','2 A2、A3']);
  await expect(cells(2)).toHaveText(['10:00 – 12:00','20','9','4','5','2 D1、D2','0']);
  const replayed=await rows.allInnerTexts();
  await box.getByLabel('触发对象去重').selectOption('group');
  await expect(cells(2).nth(5)).toHaveText('1 U01');
  await box.getByLabel('事件标识唯一范围').selectOption('device');
  await box.getByLabel('样本范围').selectOption('D2');
  await button(page,'将样本配置写入草稿').click();
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 8');
  expect(state.graph).toEqual({nodes,edges,terminals:[]});
  expect(state.saves).toHaveLength(1);
  await open(page,'8');
  await expect(box.getByLabel('触发持续秒数')).toHaveValue('0');
  await expect(box.getByLabel('自动恢复')).toHaveValue('false');
  await expect(box.getByLabel('恢复持续秒数')).toHaveValue('0');
  await button(page,'泵事件跨小时统计').click();
  await expect(box.getByLabel('事件标识唯一范围')).toHaveValue('device');
  await expect(cells(2)).toHaveText(['10:00 – 12:00','2','2','1','1','1 U01','0']);
  expect(state.errors).toEqual([]);
  if(evidence)await writeFile(evidence+'/study.json',JSON.stringify({chrome:browser.version(),original,replayed,revision:state.revision,
    sample:state.editor.alarmStudy,rows:await rows.allInnerTexts()},null,2)+'\n');
});

test('定位不完整旁路，主路重新预览、撤销、返回',async({page})=>{
  const state=await fixture(page);
  await open(page);
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','receiver');
  await button(page,'定位 receiver').click();
  await button(page,'改接 judge.out → receiver.in 并预览').click();
  await expect.poll(()=>state.previews.length).toBe(1);
  expect(state.previews[0].edges).toEqual([edges[0],{...edges[1],from:edges[0].from}]);
  await button(page,'撤销').click();
  await expect(button(page,'改接 judge.out → receiver.in 并预览')).toBeEnabled();
  expect(state.previews.at(-1).edges).toEqual(edges);
  await button(page,'算子管理').click();
  await button(page,'返回').click();
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','receiver');
  expect(state.errors).toEqual([]);
});

test('旧链接、只读和未知编辑器版本不写入',async({page})=>{
  const state=await fixture(page);
  await login(page,'6');
  await expect(page.getByText(/链接中的修订或节点已失效/)).toBeVisible();
  await expect(page.getByTestId('graph-node')).toHaveCount(0);
  await expect(page.locator('summary').filter({hasText:'告警与事件统计'})).toHaveCount(0);
  state.write=false;
  await open(page);
  await expect(panel(page).getByLabel('触发持续秒数')).toBeDisabled();
  await expect(button(page,'改接 judge.out → receiver.in 并预览')).toBeDisabled();
  await expect(button(page,'保存草稿')).toBeDisabled();
  state.write=true;
  state.editor.alarmStudy={version:2};
  await open(page);
  await expect(panel(page)).toContainText('无法识别本修订');
  await expect(panel(page).getByLabel('自动恢复')).toHaveCount(0);
  expect(state.saves).toEqual([]);
  expect(state.errors).toEqual([]);
});

test('真实场景原文以只读身份打开，未取得预检授权不改图或试算',async({page})=>{
  const {edit,request}=JSON.parse(await readFile(new URL(
    '../../../workbench-service/src/test/scenarios/scenario-planning/ALARM.json',import.meta.url),'utf8'));
  const posts=[];
  await page.route(origin+'workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://localhost:59999'}}));
  await page.route(origin+'api/**',route=>{
    const path=new URL(route.request().url()).pathname;
    if(route.request().method()==='POST')posts.push(path);
    const ok=json=>route.fulfill({json});
    if(path.endsWith('/operator-access'))return ok({spaceId:'plant',actorId:'reader',upload:false,manage:false,graphWrite:false});
    if(path.endsWith('/catalog'))return ok({items:Object.entries(request.packages).map(([operatorType,pin],i)=>({
      ...pin,operatorType,operationId:'op'+i,packageId:operatorType,packageVersion:'1.0.0',state:'AVAILABLE'
    })),nextAfter:null});
    if(path.endsWith('/graph-directory'))return ok({items:[],nextAfter:null});
    if(path.endsWith('/graphs/thermal'))return ok({graphId,title:edit.title,revision:'7',
      graphJson:edit.graphJson,editorStateJson:edit.editorStateJson,
      analysis:{status:'PARTIAL',diagnostics:[],nodes:[],plan:null}});
    return route.fulfill({status:403,json:{code:'FORBIDDEN'}});
  });
  await login(page,'6','count');
  await expect(page.getByRole('alert')).toContainText('已失效');
  await expect(page.getByTestId('graph-node')).toHaveCount(0);
  await login(page,'7','count');
  const settings=page.getByRole('region',{name:'持续告警与事件计数'});
  await expect(settings.getByLabel('恢复依据')).toBeDisabled();
  await expect(settings.getByLabel('对象去重范围')).toBeDisabled();
  await expect(button(page,'应用告警与计数并预检')).toBeDisabled();
  await expect(button(page,'运行此修订')).toHaveCount(0);
  await expect(button(page,'调试规则')).toHaveCount(0);
  expect(posts).toEqual([]);
});
