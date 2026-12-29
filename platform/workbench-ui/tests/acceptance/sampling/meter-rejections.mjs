// 独立受控反例，仅检查查证入口是否隐藏。正式定位必须另跑 pressure.py --meter。
import assert from 'node:assert/strict';
import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {projection} from '../../run-fixture.mjs';

const plan={graphId:'meter',graphRevision:'1',planFingerprint:'sha256:'+'a'.repeat(64)};
const run={id:'meter-run',version:'V1',groupId:'G1',graphRevision:'1',planFingerprint:plan.planFingerprint,
  snapshotRevision:'1',members:[],targets:[],changes:[]};
const status={graphId:'meter',published:run,run,operationId:'meter-run',instance:'RUNNING',
  controlRevision:'2',ownerEpoch:'1',actions:[]};
const start={...plan,requestId:'start',action:'START',controlRevision:'1',revision:'2',phase:'CONFIRMED',
  reason:null,instance:'RUNNING',effectiveOperation:'meter-run'};
const control='/api/control/spaces/plant';
const point=control+'/point-rules/meter';
const server=await createServer({server:{host:'127.0.0.1',hmr:false,port:0,strictPort:true},logLevel:'error'});
let browser;
try{
  await server.listen();
  const origin='http://127.0.0.1:'+server.httpServer.address().port;
  browser=await chromium.launch({channel:'chrome',headless:true});
  const page=await browser.newPage();
  const unexpected=[];
  let sequence=0,spaceId='plant',change={};
  page.on('pageerror',error=>unexpected.push(error.name));
  await page.route(origin+'/workbench-runtime.json',route=>
    route.fulfill({json:{pluginOrigin:'http://localhost:54000'}}));
  await page.route(origin+'/api/**',route=>{
    const req=route.request(),path=new URL(req.url()).pathname;
    const send=json=>route.fulfill({json});
    if(req.method()!=='GET')unexpected.push(req.method());
    if(path==='/api/t05/spaces/plant/operator-access'){
      return send({spaceId:'plant',actorId:'observer',graphWrite:false,upload:false,manage:false});
    }
    if(path===control+'/runs'){
      const data=projection(++sequence);
      const row={...plan,operationId:'meter-run',runScope:'meter-run',title:'计量父运行',version:'V1',
        latestVersion:'V1',groupId:'G1',ownerEpoch:'1',controlRevision:'2',observedAt:data.observedAt,
        instance:'RUNNING',calculation:'WAITING',cause:'WAITING_INPUT',commit:'NONE',delivery:'NONE',
        changes:[],actions:[],nodes:[],edges:[],members:[],queues:[],sources:[],deliveries:[],
        frames:[],recovery:[],history:[],...change};
      return send({...data,spaceId,items:[row]});
    }
    if(path==='/api/workbench/spaces/plant/graphs/meter/revisions/1/scenario-publication')return send(plan);
    if(path===point+'/commands/start')return send(start);
    if(path===point+'/commands/prior')return send({...start,requestId:'prior',effectiveOperation:'prior-run'});
    if(path===point)return send(status);
    unexpected.push(path);
    return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
  });
  await page.goto(origin+'/?space=plant&view=run');
  await page.locator('#credential').fill('M'.repeat(40));
  const button=name=>page.getByRole('button',{name,exact:true});
  await button('连接工作台').click();
  await page.getByText('采样发布与启动查证',{exact:true}).click();
  const panel=page.getByRole('region',{name:'采样发布查证'});
  const link=panel.getByRole('button',{name:'查看对应运行'});
  await panel.getByLabel('采样规则标识').fill('meter');
  await panel.getByLabel('保存修订').fill('1');
  async function query(id){
    await panel.getByLabel('原命令请求号').fill(id);
    await button('核对采样修订').click();
    await expect(panel).toContainText('原请求 '+id+' · 启动已确认');
  }
  await query('start');
  await expect(link).toBeVisible();

  // 先建立有效链接，再逐次撤下依据，避免面板未加载造成隐藏断言误过。
  for(const mismatch of [{graphRevision:undefined,planFingerprint:undefined},
    {graphRevision:undefined},{planFingerprint:undefined},{graphRevision:'2'},
    {planFingerprint:'sha256:'+'b'.repeat(64)},{version:'V2'}]){
    change=mismatch;
    await button('刷新观测').click();
    await expect(panel).toContainText('当前列表没有可核对的原运行');
    await expect(link).toHaveCount(0);
    change={};
    await button('刷新观测').click();
    await expect(link).toBeVisible();
  }
  await query('prior');
  await expect(panel).toContainText('启动实例 prior-run');
  await expect(link).toHaveCount(0);
  await query('start');
  await expect(link).toBeVisible();
  spaceId='other';
  await button('刷新观测').click();
  await expect(page.getByText(/运行观测不可用或已停更/)).toBeVisible();
  await expect(panel).toHaveCount(0);
  assert.deepEqual(unexpected,[]);
  console.log('计量定位受控拒绝通过，未执行正式代理联验');
}finally{
  await browser?.close();
  await server.close();
}
