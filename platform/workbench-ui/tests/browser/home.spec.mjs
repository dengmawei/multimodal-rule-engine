import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {projection} from '../run-fixture.mjs';
import {mkdir} from 'node:fs/promises';

const evidence=process.env.HOME_EVIDENCE;
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const graph='temperature',token='T'.repeat(40);
let vite,origin,state;

function fixture(req,res,next){
  const path=req.url.split('?')[0];
  function send(body,status=200){
    res.writeHead(status,{'Content-Type':'application/json'});
    res.end(JSON.stringify(body));
  }
  if(path==='/workbench-runtime.json')return send({pluginOrigin:'http://localhost:59999'});
  if(!path.startsWith('/api/'))return next();
  if(req.headers.authorization!=='Bearer '+token)return send({code:'UNAUTHENTICATED'},401);
  const spaceId=path.split('/spaces/')[1]?.split('/')[0];
  if(req.method!=='GET')state.writes.push(path);
  if(path.endsWith('/operator-access'))return send({spaceId,actorId:state.actor,graphWrite:state.write,manage:false,upload:false});
  if(path.endsWith('/runs')){
    if(state.offline)return send({code:'UNAVAILABLE'},503);
    if(state.runDenied)return send({code:'FORBIDDEN'},403);
    const data=projection(++state.seq);
    const [row]=data.items;
    Object.assign(row,{eventId:'wait-102',reason:'等待 P102',eventExpired:!!state.expired});
    row.members[0].state='VALID';
    row.members[1].state=state.recovered?'RECOVERED':'EXPIRED';
    if(state.recovered)Object.assign(row,{reason:'P102 已恢复',cause:'NONE',calculation:'NORMAL',waitMillis:null});
    return send({...data,spaceId,items:state.run?[row]:[]});
  }
  if(path.endsWith('/catalog'))return send({items:[],nextAfter:null});
  const title='机组实时均温 · G1',revision=state.revision;
  if(path.endsWith('/graph-directory'))return send({items:[{title,graphId:graph,revision,analysisState:'PARTIAL'}],nextAfter:null});
  if(path.endsWith('/graphs/'+graph)){
    if(state.deny)return send({code:'FORBIDDEN'},403);
    const nodes=[{nodeId:'associate',operatorType:'成员关联',packageDigest:'sha256:'+'a'.repeat(64),catalogGeneration:'1',configJson:'{}'}];
    return send({title,graphId:graph,revision,graphJson:JSON.stringify({nodes,edges:[]}),editorStateJson:'{}',
      analysis:{status:'PARTIAL',diagnostics:[]}});
  }
  return send({code:'NOT_FOUND'},404);
}
test.beforeAll(async()=>{
  if(evidence)await mkdir(evidence,{recursive:true});
  vite=await createServer({server:{host:'127.0.0.1',port:Number(process.env.HOME_FIXTURE_PORT||0),strictPort:true,hmr:false},
    plugins:[{name:'home-http',configureServer(server){server.middlewares.use(fixture);}}]});
  await vite.listen();
  origin='http://127.0.0.1:'+(process.env.HOME_PROXY_PORT||vite.httpServer.address().port);
});
test.afterAll(async()=>{await vite?.close();});
test.beforeEach(()=>{state={actor:'operator',write:true,revision:'7',seq:0,writes:[]};});
async function login(page,query=''){
  await page.goto(origin+'/'+query);
  await page.locator('#space').fill('plant');
  await page.locator('#credential').fill(token);
  await button(page,'连接工作台').click();
}
async function capture(page,name){
  if(evidence)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}
const direct='?space=plant&view=graph&graph=temperature&revision=7&node=associate';
const selected=page=>page.locator('.graph-workbench .graph-node-selected .graph-node-handle');
test('未提供窗口接口时由用户主动查询，失败不切换评审数据',async({page})=>{
  const requests=[];
  page.on('request',request=>{if(request.url().endsWith('/runs/alerts'))requests.push(request.method());});
  await login(page);
  await expect(button(page,'查询窗口异常')).toBeVisible();
  expect(requests).toEqual([]);
  await button(page,'查询窗口异常').click();
  await expect(page.getByText(/无法读取窗口异常/)).toBeVisible();
  await expect(button(page,'定位窗口节点')).toHaveCount(0);
  expect(requests).toEqual(['GET']);
});
for(const write of [true,false])test('首次进入只提供有权入口 '+(write?'编辑':'只读'),async({page})=>{
  state.write=write;
  if(!write)state.actor='reader';
  await login(page);
  await expect(page).toHaveURL(/view=home$/);
  await expect(page.locator('.guide button strong')).toHaveText(['查看数据接入','查看业务资产',write?'编排规则':'查看规则']);
  await expect(page.locator('.entry-page')).toContainText(write?'继续编辑':'规则只读');
  await expect(page.locator('.empty')).toContainText('还没有访问记录');
  await capture(page,write?'editor':'reader');
  await page.locator('.guide button').last().click();
  await expect(button(page,'创建规则')).toBeEnabled({enabled:write});
  await button(page,'返回').click();
  await expect(page.locator('.guide')).toBeVisible();
  expect(state.writes).toEqual([]);
});
for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]){
  test('首页搜索、精确修订节点与返回 '+width+'×'+height,async({page})=>{
    await page.setViewportSize({width,height});
    await login(page,direct);
    await expect(selected(page)).toBeFocused();
    await button(page,'首页').click();
    const search=page.getByLabel('查询访问记录');
    await search.fill('missing');
    await expect(page.locator('.draft')).toHaveCount(0);
    await search.fill('associate');
    await button(page,'收藏').click();
    await button(page,'我的收藏').click();
    await expect(page.locator('.draft')).toContainText('修订 7 · 节点 associate');
    await expect(button(page,'定位节点')).toBeInViewport({ratio:0.95});
    expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(width);
    await capture(page,'home-'+width);
    await button(page,'定位节点').click();
    await expect(page).toHaveURL(origin+'/'+direct);
    await expect(selected(page)).toBeFocused();
    await expect(selected(page)).toBeInViewport({ratio:0.95});
    await button(page,'返回').click();
    await expect(button(page,'取消收藏')).toBeVisible();
    await expect(search).toHaveValue('associate');
    await expect(button(page,'我的收藏')).toHaveAttribute('aria-pressed','true');
    expect(state.writes).toEqual([]);
  });
}
test('点击时修订已变，保留未保存输入并先对比',async({page})=>{
  await login(page,direct);
  const title=page.getByLabel('规则名称',{exact:true});
  await title.fill('本地修改');
  await button(page,'首页').click();
  await expect(button(page,'定位节点')).toBeVisible();
  state.revision='8';
  await button(page,'定位节点').click();
  await expect(page.getByRole('table',{name:'修订差异'})).toContainText('本地修改');
  await expect(title).toHaveValue('本地修改');
  await expect(button(page,'保存草稿')).toBeDisabled();
  await button(page,'返回').click();
  await expect(page.locator('.draft')).toContainText('服务端已更新至修订 8');
  await capture(page,'conflict');
  await button(page,'比较修订').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 7');
  expect(state.writes).toEqual([]);
});
test('切换空间和主体隔离收藏，服务拒读撤下引用与旧画布',async({page})=>{
  await login(page,direct);
  await expect(selected(page)).toBeFocused();
  await button(page,'首页').click();
  await button(page,'收藏').click();
  await button(page,'切换空间').click();
  await page.getByLabel('目标空间 ID').fill('other');
  await button(page,'确认切换').click();
  await expect(page).toHaveURL(/space=other&view=home/);
  await button(page,'我的收藏').click();
  await expect(page.locator('.draft')).toHaveCount(0);
  await capture(page,'other');
  state.actor='peer';
  await login(page);
  await expect(page.locator('.empty')).toContainText('还没有访问记录');
  state.actor='operator';
  await login(page);
  await button(page,'我的收藏').click();
  await button(page,'定位节点').click();
  await expect(selected(page)).toBeFocused();
  state.deny=true;
  await button(page,'返回').click();
  await expect(page.locator('.drafts [role=alert]')).toContainText('无权访问');
  await expect(page.locator('body')).not.toContainText('机组实时均温');
  expect(await page.evaluate(()=>JSON.stringify(localStorage))).not.toContain('temperature');
});
test('空间切换后同操作、同机组和同版本仍拒收原空间迟到的观测',async({page})=>{
  state.run=true;
  await login(page);
  await button(page,'已核实异常 1').click();
  const started=Promise.withResolvers(),release=Promise.withResolvers(),returned=Promise.withResolvers();
  await page.route('**/spaces/plant/runs',async route=>{
    const late=projection(999);
    late.items[0].title='原空间迟到运行';
    started.resolve();
    await release.promise;
    try { await route.fulfill({json:late}); } finally { returned.resolve(); }
  });
  await button(page,'刷新观测').click();
  await started.promise;
  await button(page,'切换空间').click();
  await page.getByLabel('目标空间 ID').fill('other');
  state.recovered=true;
  await button(page,'确认切换').click();
  const row=page.locator('button.obs-row');
  await expect(row).toContainText('P102 已恢复');
  await expect(button(page,'全部运行 1')).toHaveAttribute('aria-pressed','true');
  await row.click();
  release.resolve();
  await returned.promise;
  await expect(page).toHaveURL(/space=other&view=run&operation=op-1&group=G1/);
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
  await expect(page.locator('.observations:visible')).toContainText('P102 已恢复');
  await button(page,'返回').click();
  await expect(row).toContainText('P102 已恢复');
  await expect(page.locator('body')).not.toContainText('原空间迟到运行');
  expect(state.writes).toEqual([]);
});

test('空快照后读取失败只报未知，不再断言没有运行',async({page})=>{
  await login(page);
  const summary=page.locator('.entry-page .observations');
  await expect(summary).toContainText('暂无可见运行');
  state.offline=true;
  await button(page,'刷新观测').click();
  await expect(summary).toContainText('当前状态未知');
  await expect(summary).not.toContainText('暂无可见运行');
  if(process.env.REVIEW_EVIDENCE)await summary.screenshot({path:process.env.REVIEW_EVIDENCE+'/unknown.png'});
});

test('返回同一运行后刷新结果，断流标时，原事件失效与撤权',async({page})=>{
  state.run=true;
  await page.setViewportSize({width:390,height:844});
  await login(page);
  const summary=page.locator('.entry-page .observations');
  const row=summary.locator('button.obs-row');
  await expect(row).toContainText('等待 P102');
  await expect(row).toContainText('wait-102');
  await expect(row).toBeInViewport();
  await capture(page,'waiting');
  await row.click();
  const detail=page.getByRole('region',{name:'运行诊断'});
  const target=new URL(page.url()).searchParams;
  expect(Object.fromEntries(target)).toMatchObject({
    graph,operation:'op-1',group:'G1',node:'associate',scope:'run-1',version:'V3',
    event:'wait-102',observedAt:'2026-12-20T04:00:31.000Z'
  });
  await expect(detail).toContainText('等待 P102');
  await expect(detail).toContainText('wait-102');
  await expect(detail.locator('.graph-node-selected')).toHaveAttribute('data-node-id','associate');
  await page.evaluate(()=>window.scrollTo(0,0));
  await capture(page,'detail');
  state.recovered=true;
  await detail.getByRole('button',{name:'刷新观测'}).click();
  await expect(detail).toContainText('P102 已恢复');
  await button(page,'返回').click();
  await expect(row).toContainText('P102 已恢复');
  await capture(page,'recovered');
  state.offline=true;
  await summary.getByRole('button',{name:'刷新观测'}).click();
  await expect(summary).toContainText('当前状态未知');
  await expect(summary).toContainText('最后快照');
  await expect(row).toContainText('P102 已恢复');
  await expect(summary).not.toContainText('已停止');
  await capture(page,'stale');
  state.offline=false;
  await summary.getByRole('button',{name:'刷新观测'}).click();
  await expect(summary).toContainText('观测时间');
  await row.click();
  state.expired=true;
  await detail.getByRole('button',{name:'刷新观测'}).click();
  await expect(detail).toContainText('原事件已失效');
  await button(page,'返回').click();
  await expect(summary).toContainText('原事件已失效');
  await capture(page,'expired');
  state.runDenied=true;
  await summary.getByRole('button',{name:'刷新观测'}).click();
  await expect(summary).toContainText('没有运行观测权限');
  await expect(summary).not.toContainText('P102');
  expect(state.writes).toEqual([]);
});
