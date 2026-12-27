import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir,writeFile} from 'node:fs/promises';
import {projection} from '../run-fixture.mjs';
import {handover} from '../transfer-fixture.mjs';
import {pressureRun} from '../pressure-diagnosis.mjs';
import {archiveFixture,stagedRun} from '../fixtures/backlog.mjs';
import {managedRun} from '../fixtures/managed-run.mjs';
import managedStart from '../fixtures/managed-start.json' with {type:'json'};
import stageSample from '../../../docs/stage-observation/stage-progress.json' with {type:'json'};
import backupSample from '../../../docs/managed-services/samples/pressure-backup.json' with {type:'json'};
import {trialFrames} from '../acceptance/diagnosis-trial.mjs';

let server,origin,state;
const evidence=process.env.RUN_EVIDENCE;
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const rows=page=>page.locator('button.obs-row:visible');
const capture=async(page,name)=>{
  if (evidence) await page.screenshot({path:evidence+'/'+name+'.png',fullPage:true});
};
async function fixture(req,res,next) {
  const {pathname,searchParams}=new URL(req.url,'http://localhost');
  function send(body,status=200) {
    res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});
    res.end(JSON.stringify(body));
  }
  if (pathname==='/workbench-runtime.json') return send({pluginOrigin:'http://localhost:54000'});
  if (!pathname.startsWith('/api/')) return next();
  if (req.headers.authorization!=='Bearer '+'M'.repeat(40)) return send({code:'UNAUTHENTICATED'},401);
  if (pathname.endsWith('/operator-access')) return send({spaceId:'plant',actorId:'observer',graphWrite:false,upload:false,manage:false});
  if (pathname==='/api/workbench/spaces/plant/graphs/pressure/sampling-trial' && state.capture) {
    let body='';
    for await (const chunk of req) body+=chunk;
    const input=state.trial=JSON.parse(body);
    const {base,rows,startMillis,endMillis,captureLimit,selectedNodeId}=input;
    return send({graphId:'pressure',preview:null,simulatedPoints:[],fixture:{rows,startMillis,endMillis,captureLimit},
      candidate:null,comparison:null,base:{version:base,complete:false,assertions:[],coverage:[],status:'NOT_EVALUATED',
        evidence:{runScope:'isolated-scope',planFingerprint:base.planFingerprint,fixtureDigest:'sha256:'+'b'.repeat(64),
          selectedNodeId,nodes:['input','mean'],observations:[],truncated:false,total:0,processed:rows.length}}});
  }
  const managed='/api/control/spaces/plant/rules/pump/managed-runs/http-run';
  if(pathname.startsWith(managed)&&state.managedCalls){
    state.managedCalls.push([req.method,pathname]);
    if(state.blocked&&pathname===managed)return send({code:'ACCESS_DENIED'},403);
    if(pathname===managed+'/commands/missing')return send(managedStart);
    if(pathname===managed+'/commands/unseen')return send({code:'COMMAND_NOT_OBSERVED'},404);
    if(pathname===managed+'/commands/unknown')return send({code:'MANAGED_RESULT_UNKNOWN'},503);
    if(pathname===managed)return send({...managedStart.atDecision,interrupted:true,revision:'2'});
    return send({code:'NOT_FOUND'},404);
  }
  const base='/api/control/spaces/plant/runs';
  if (!pathname.startsWith(base)) return send({code:'NOT_FOUND'},404);
  const s=state;
  if (req.method!=='GET') {
    let json='';
    for await (const chunk of req) json+=chunk;
    const intent=JSON.parse(json);
    if (pathname.endsWith('/captures') && s.capture) return send(s.capture(intent));
    s.posts.push(intent);
    if (s.revoked) return send({code:'FORBIDDEN'},403);
    if (s.conflict) return send({code:'CONTROL_REVISION_CONFLICT'},409);
    if (s.lost) return send({code:'RESULT_UNKNOWN'},504);
    s.instance=intent.action==='RESUME'?'RUNNING':intent.action==='STOP'?'STOPPED':'PAUSED';
    return send({...intent,phase:'CONFIRMED',revision:'5',instance:s.instance,effectiveOperation:intent.operationId});
  }
  if (pathname===base) {
    s.reads++;
    if (s.denied) return send({code:'FORBIDDEN'},403);
    if (s.failed) return send({code:'UNAVAILABLE'},503);
    const data=projection(s.stalled?s.seq:++s.seq);
    for (const item of data.items) {
      item.ownerEpoch=s.epoch;
      item.instance=s.instance;
      item.actions=s.revoked||s.instance==='STOPPED'?[]:s.instance==='PAUSED'?['RESUME']:item.actions;
    }
    s.project?.(data);
    return send(data);
  }
  const intent=s.posts.at(-1);
  if (intent && pathname===base+'/'+intent.operationId+'/commands/'+intent.requestId) {
    s.verified.push(intent.requestId);
    s.instance='PAUSED';
    return send({...intent,phase:'CONFIRMED',revision:'5',instance:s.instance,effectiveOperation:intent.operationId});
  }
  const query=Object.fromEntries(searchParams);
  s.checks.push(query);
  if (pathname.endsWith('/frames')) {
    if (s.delay) await new Promise(resolve=>s.release=resolve);
    return send({...query,state:'COMMITTED'});
  }
  if (s.noReceipt) return send({code:'UNAVAILABLE'},503);
  return send({...query,state:'ACKNOWLEDGED',receiptId:'receipt-'+query.targetId});
}
test.beforeAll(async()=>{
  if (evidence) await mkdir(evidence,{recursive:true});
  server=await createServer({server:{host:'127.0.0.1',hmr:false,port:Number(process.env.RUN_FIXTURE_PORT||0),strictPort:true},
    plugins:[{name:'run-http-fixture',configureServer(vite){vite.middlewares.use(fixture);}}]});
  await server.listen();
  origin='http://127.0.0.1:'+(process.env.RUN_PROXY_PORT||server.httpServer.address().port);
});
test.afterAll(async()=>{await server?.close();});
test.beforeEach(({page})=>{
  state={seq:0,reads:0,epoch:'7',instance:'RUNNING',posts:[],verified:[],checks:[],errors:[]};
  const s=state;
  page.on('pageerror',error=>s.errors.push(error.message));
});
test.afterEach(async({},info)=>{
  state.release?.();
  expect(state.errors).toEqual([]);
  if (evidence) await writeFile(evidence+'/'+info.title.split(' ')[0]+'.json',JSON.stringify(state,null,2));
});
async function login(page,target='run') {
  await page.goto(origin+'/?space=plant&view='+target);
  await page.locator('#credential').fill('M'.repeat(40));
  await button(page,'连接工作台').click();
  await expect(page.locator('.observations:visible')).toContainText('机组实时均温');
}
for (const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]) {
  test(width+' 查询、节点定位、样本冻结和返回',async({page})=>{
    await page.setViewportSize({width,height});
    await login(page);
    await expect(rows(page)).toHaveCount(4);
    await capture(page,'overview-'+width);
    await page.getByLabel('查询正式运行').fill('G1');
    await expect(rows(page)).toHaveCount(1);
    await rows(page).click();
    await expect(page).toHaveURL(/operation=op-1&group=G1&node=associate/);
    await expect(page.locator('.observations .graph-node-selected button')).toBeFocused();
    if (width===390) {
      const node=await page.locator('.observations .graph-node-selected').boundingBox();
      const nav=await page.locator('.workbench-nav').boundingBox();
      expect(node.y+node.height).toBeLessThanOrEqual(nav.y);
    }
    await expect(page.locator('.obs-version')).toContainText('新增成员 P103');
    await expect(page.locator('.obs-version')).toContainText('最新发布版 V4');
    await button(page,'暂停观察').click();
    const reads=state.reads;
    for (const [time,label] of [['14.999','有效'],['15','到期'],['16','已恢复']]) {
      await button(page,time+' 秒').click();
      await expect(page.locator('.obs-members')).toContainText('P101 · '+label);
      await expect(page.locator('.observations .graph-node-selected')).toHaveCount(time==='15'?1:0);
      await expect(page).toHaveURL(/node=associate/);
      await expect(button(page,'暂停规则')).toHaveCount(0);
      if (time==='15') await capture(page,'frozen-'+width);
    }
    expect(state.reads).toBe(reads);
    await button(page,'返回实时').click();
    await expect(button(page,'暂停规则')).toBeVisible();
    await expect(page.locator('.obs-members')).toContainText('P101 · 到期');
    expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(width);
    await button(page,'返回').click();
    await expect(page.getByLabel('查询正式运行')).toHaveValue('G1');
    await expect(rows(page)).toHaveCount(1);
    expect(state.posts).toEqual([]);
  });
}
async function openPressure(page) {
  state.project=data=>{data.items[0]=pressureRun();};
  await login(page);
  await rows(page).filter({hasText:'GB20'}).click();
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
}

test('pressure 读图核对缺员、恢复、等待周期和原请求，冻结不借实时交付',async({page})=>{
  await page.setViewportSize({width:1440,height:960});
  await openPressure(page);
  const proof=page.getByRole('region',{name:'节点证据'});
  await button(page,'15 秒').click();
  await expect(page.locator('.obs-coverage')).toContainText('39 / 40');
  await expect(page.locator('.obs-members')).toContainText('P061 · 到期');
  await expect(page.locator('.obs-members')).toContainText('采样自然过期');
  await expect(proof).toContainText('成员关联');
  await expect(button(page,'查询原回执')).toHaveCount(0);
  await capture(page,'missing-pressure');
  await button(page,'16 秒').click();
  await expect(page.locator('.obs-coverage')).toContainText('40 / 40');
  await expect(proof).toContainText('0.79 MPa');
  await expect(button(page,'限时取样')).toBeDisabled();
  await capture(page,'mean-pressure');
  await proof.getByRole('button',{name:'output / result'}).click();
  await expect(proof).toContainText('结果输出');
  await button(page,'18 秒').click();
  await expect(proof).toContainText('等待周期');
  await expect(proof).toContainText('04:00:20');
  await expect(page.locator('.obs-targets')).toContainText('未提供交付记录');
  await capture(page,'period-pressure');
  await button(page,'返回实时').click();
  await expect(page.locator('.obs-targets')).toContainText('目标等待 1200 ms');
  await button(page,'查询原回执').click();
  await expect(page.locator('.obs-targets')).toContainText('已确认回执 receipt-B');
  expect(state.checks).toEqual([expect.objectContaining({targetId:'B',effectId:'effect-B',attemptId:'try-B',
    version:'V3',operationId:'pressure-run',groupId:'GB20',ownerEpoch:'7'})]);
  await capture(page,'receipt-pressure');
  state.project=data=>{
    const row=data.items[0]=pressureRun();
    Object.assign(row.history[0].members[0],{state:'INVALIDATED',invalidReason:'UPSTREAM_EXPIRED',
      cause:{assetId:'P061',businessPointId:'inlet'}});
    row.history[0].reason='上游已明确撤回压差';
  };
  await button(page,'刷新观测').click();
  await expect(button(page,'刷新观测')).toBeEnabled();
  await button(page,'15 秒').click();
  await expect(page.locator('.obs-members')).toContainText('明确失效');
  await expect(page.locator('.obs-members')).toContainText('P061 / inlet');
  await expect(page.locator('.obs-members')).not.toContainText('自然过期');
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(390);
  await page.locator('.obs-members').evaluate(el=>el.scrollIntoView({block:'center'}));
  if (evidence) await page.screenshot({path:evidence+'/invalidated-mobile.png'});
  expect(state.posts).toEqual([]);
});

test('sampling 仅授权节点跟随已有轮询，限时退出，缺口和撤权不能保留通过结论',async({page})=>{
  await page.clock.install();
  await openPressure(page);
  await expect(button(page,'限时取样')).toBeDisabled();
  await page.locator('.graph-node[data-node-id="mean"] button').click();
  const proof=page.getByRole('region',{name:'节点证据'});
  await button(page,'限时取样').click();
  await expect(proof).toContainText('取样中 · 1 条');
  const reads=state.reads;
  state.project=data=>{data.items[0]=pressureRun(2);};
  await button(page,'刷新观测').click();
  await expect(proof).toContainText('取样中 · 2 条');
  expect(state.reads).toBe(reads+1);
  await page.clock.fastForward(15001);
  await expect(proof).toContainText('短样本隔离对比 · 样本断言通过');
  await expect(proof).toContainText('已到期，样本已清除');
  await expect(proof.locator('.values')).toHaveCount(0);
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
  await capture(page,'comparison');
  await button(page,'限时取样').click();
  state.project=data=>{data.items[0]=pressureRun(4);};
  await button(page,'刷新观测').click();
  await expect(proof).toContainText('取样中 · 2 条');
  await page.clock.fastForward(15001);
  await expect(proof).toContainText('短样本隔离对比 · 证据不足');
  await expect(proof).not.toContainText('通过');
  await capture(page,'gap');
  await button(page,'限时取样').click();
  await button(page,'停止取样').click();
  await expect(proof).toContainText('已提前停止');
  state.project=data=>{
    const row=data.items[0]=pressureRun(5);
    row.nodes.find(n=>n.nodeId==='mean').samplingAllowed=false;
  };
  await button(page,'刷新观测').click();
  await expect(button(page,'限时取样')).toBeDisabled();
  await expect(proof).not.toContainText('短样本隔离对比');
  expect(state.posts).toEqual([]);
});

for (const [node,short,verdict] of [['point',false,'样本断言通过'],['http',false,'预期不符'],['http',true,'证据不足']]) {
  test('隔离报告 '+node+' '+verdict+'，限时观察只跟随现有读取',async({page})=>{
    const frames=trialFrames(node,short);
    await page.clock.install();
    let index=0;
    state.project=data=>{data.items[0]=frames[index];};
    await login(page);
    await rows(page).filter({hasText:'压差隔离对照'}).click();
    const proof=page.getByRole('region',{name:'节点证据'});
    await button(page,'限时取样').click();
    await expect(proof).toContainText('取样中 · 1 条');
    const before=state.reads;
    for (let i=1;i<frames.length;i++) {
      index=i;
      await button(page,'刷新观测').click();
      await expect(proof).toContainText('取样中 · '+(i+1)+' 条');
    }
    expect(state.reads).toBe(before+frames.length-1);
    await page.clock.fastForward(15001);
    await expect(proof).toContainText('短样本隔离对比 · '+verdict+' · '+frames.length+' 条');
    if (short) await expect(proof).not.toContainText('通过');
    await expect(button(page,'查询原回执')).toHaveCount(0);
    await expect(page.getByRole('button',{name:/重发/})).toHaveCount(0);
    expect(state.posts).toEqual([]);
    expect(state.checks).toEqual([]);
    await capture(page,short?'trial-short':'trial-'+node);
  });
}

test('首页关注筛选、目标交付、诊断和运行列表分别返回原版本和条件',async({page})=>{
  await page.setViewportSize({width:1440,height:900});
  state.project=({items})=>{
    items[0].eventExpired=true;
    items[1].deliveries=[];
    Object.assign(items[2],{eventId:'output-102',deliveryBacklog:'18'});
    items.push({...items[3],operationId:'op-5',groupId:'G5',runScope:'run-5'});
  };
  await login(page,'home');
  const issues=button(page,'已核实异常 3');
  await expect(issues).toBeVisible();
  await expect(button(page,'状态未知 2')).toBeVisible();
  await expect(rows(page)).toHaveCount(4);
  await expect(rows(page).first()).toContainText('原事件已失效');
  await expect(rows(page).first()).not.toContainText('缺少成员');
  await expect(rows(page).nth(1)).toContainText('首因未知');
  await button(page,'查看全部 5 条运行').click();
  await expect(rows(page)).toHaveCount(5);
  await capture(page,'home-evidence');
  await issues.click();
  await expect(rows(page)).toHaveCount(3);
  const g3=rows(page).first();
  await expect(g3.locator('[data-label="计算进度"]')).toHaveText('正常');
  await expect(g3.locator('[data-label="目标交付"]')).toContainText('待结清 18 笔');
  await expect(g3).toContainText('A · 回执待确认');
  await expect(g3).toContainText('B · 已确认');
  await g3.click();
  const address=page.url();
  expect(Object.fromEntries(new URL(address).searchParams)).toMatchObject({
    space:'plant',operation:'op-3',scope:'run-3',graph:'temperature',group:'G3',
    version:'V4',node:'output',event:'output-102'
  });
  await expect(page.locator('.obs-targets')).toContainText('receipt-B');
  await button(page,'返回').click();
  await expect(issues).toHaveAttribute('aria-pressed','true');
  await expect(g3).toHaveAttribute('aria-current','true');
  await expect(g3).toBeFocused();
  await button(page,'查询运行状态').click();
  const query=page.getByLabel('查询正式运行');
  const cause=page.getByLabel('按首因筛选');
  await query.fill('V4');
  await cause.selectOption('UNKNOWN');
  await page.getByLabel(/关注阈值/).fill('10');
  await expect(rows(page)).toHaveCount(1);
  await capture(page,'filtered');
  await rows(page).click();
  await expect(page).toHaveURL(address);
  await capture(page,'diagnosis');
  await page.goBack();
  await expect(query).toHaveValue('V4');
  await expect(cause).toHaveValue('UNKNOWN');
  await expect(page.getByLabel(/关注阈值/)).toHaveValue('10');
  await expect(g3).toHaveAttribute('aria-current','true');
  await page.goBack();
  await expect(issues).toHaveAttribute('aria-pressed','true');
  await expect(g3).toContainText('运行版 V4');
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(390);
  await capture(page,'mobile-return');
  expect(state.posts).toEqual([]);
});

test('运行换版不接管旧地址，快照失效时不保留异常数和操作',async({page})=>{
  await login(page,'home');
  await rows(page).first().click();
  state.project=data=>{data.items[0].version='V4';};
  await button(page,'刷新观测').click();
  await expect(page.getByRole('region',{name:'运行诊断'})).toContainText('原运行实例已失效');
  await expect(page.locator('.obs-version')).toHaveCount(0);
  await expect(button(page,'暂停规则')).toHaveCount(0);
  await button(page,'返回').click();
  await expect(page.locator('.entry-page')).toContainText('原运行实例已失效');
  await expect(rows(page).first()).not.toHaveAttribute('aria-current','true');
  state.project=data=>{data.fresh=false;};
  await button(page,'刷新观测').click();
  await expect(button(page,'已核实异常 —')).toBeVisible();
  await expect(rows(page).first()).toContainText('当前状态未知');
  await expect(rows(page).first()).not.toContainText('等待新读数');
  await capture(page,'expired');
  expect(state.posts).toEqual([]);
});

test('样例启动查询迟到，不能把正式运行切换到旧操作',async({page})=>{
  const started=Promise.withResolvers(),release=Promise.withResolvers();
  await page.route('**/sample-starts/lookup',async route=>{
    started.resolve();
    await release.promise;
    await route.fulfill({json:{requestId:'lookup',operationId:'other'}});
  });
  await login(page);
  await page.getByText('启动与收尾',{exact:true}).click();
  await page.getByLabel('原启动请求 ID').fill('lookup');
  await button(page,'查询原启动').click();
  await started.promise;
  await rows(page).first().click();
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
  const received=page.waitForResponse(response=>response.url().endsWith('/sample-starts/lookup'));
  release.resolve();
  await received;
  await expect(page).toHaveURL(/operation=op-1&group=G1/);
  await button(page,'返回').click();
  await page.getByText('启动与收尾',{exact:true}).click();
  await expect(button(page,'查询原启动')).toBeEnabled();
  await expect(page.getByLabel('运行操作 ID')).toHaveValue('');
  await expect(page.getByLabel('原启动请求 ID')).toHaveValue('lookup');
  expect(state.posts).toHaveLength(0);
});

test('同一运行总览多次进入，前进后退分别恢复筛选与正式版本',async({page})=>{
  await login(page);
  const query=page.getByLabel('查询正式运行');
  const filter=page.getByLabel('按首因筛选');
  await query.fill('G1');
  await filter.selectOption('MISSING');
  await rows(page).click();
  await expect(page.locator('.location-bar')).toContainText('运行版 V3');
  await button(page,'返回运行总览').click();
  await query.fill('G3');
  await filter.selectOption('UNKNOWN');
  await expect(rows(page)).toHaveCount(1);
  await page.goBack();
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
  await page.goBack();
  await expect(query).toHaveValue('G1');
  await expect(filter).toHaveValue('MISSING');
  await page.goForward();
  await page.goForward();
  await expect(query).toHaveValue('G3');
  await expect(filter).toHaveValue('UNKNOWN');
  expect(await page.evaluate(()=>JSON.stringify(history.state))).not.toContain('G3');
  expect(state.posts).toHaveLength(0);
});

test('causes 四类首因独立筛选，原帧与回执查证不追加发送，换代丢弃迟到响应',async({page})=>{
  await login(page);
  for (const cause of ['MISSING','PENDING','FAILED','UNKNOWN']) {
    await page.getByLabel('按首因筛选').selectOption(cause);
    await expect(rows(page)).toHaveCount(1);
    await rows(page).click();
    await expect(page.locator('.observations .graph-node-selected')).toHaveAttribute('data-node-id',
      cause==='MISSING'?'associate':cause==='FAILED'?'mean':'output');
    await capture(page,cause);
    if (cause!=='UNKNOWN') await button(page,'返回运行总览').click();
  }
  await expect(page.locator('.obs-evidence')).toContainText('缺口 3 增量缺失');
  await expect(page.locator('.obs-evidence')).toContainText('占用 32 / 32');
  await expect(page.locator('.obs-evidence')).toContainText('偏移 702');
  await expect(page.locator('.obs-evidence')).toContainText('阶段下一位置 23');
  await button(page,'查询原帧').click();
  await expect(page.locator('.obs-evidence')).toContainText('原帧已提交');
  state.noReceipt=true;
  await button(page,'查询原回执').click();
  await expect(page.locator('.obs-targets')).toContainText('结果未知');
  state.noReceipt=false;
  await button(page,'查询原回执').click();
  await expect(page.locator('.obs-targets')).toContainText('已确认回执 receipt-A');
  await expect(page.locator('.obs-targets')).toContainText('不会重新发送');
  expect(state.checks[1]).toEqual(state.checks[2]);
  await capture(page,'receipt');
  state.delay=true;
  await button(page,'查询原帧').click();
  await expect.poll(()=>!!state.release).toBe(true);
  state.epoch='8';
  await button(page,'刷新观测').click();
  await expect(page.locator('.observations:visible')).toContainText('持有代次 8');
  state.release();
  await expect(page.locator('.obs-evidence')).not.toContainText('原帧已提交');
  expect(state.posts).toEqual([]);
});
async function confirm(page,action) {
  await button(page,action).click();
  await button(page,'核对并'+action).click();
  await button(page,'确认提交').click();
}
test('commands 确认后单写，按原请求查证，授权变化和竞争拒绝',async({page})=>{
  await login(page);
  await rows(page).first().click();
  await button(page,'停止规则').click();
  await button(page,'核对并停止规则').click();
  await button(page,'取消').click();
  expect(state.posts).toEqual([]);
  state.lost=true;
  await confirm(page,'暂停规则');
  await expect(button(page,'查证原请求')).toBeVisible();
  if(process.env.REVIEW_EVIDENCE)await page.getByRole('dialog').screenshot({path:process.env.REVIEW_EVIDENCE+'/command.png'});
  await capture(page,'unconfirmed');
  await button(page,'查证原请求').click();
  await expect(page.getByRole('dialog')).toContainText('操作已确认');
  expect(state.verified).toEqual([state.posts[0].requestId]);
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  await expect(page.locator('.obs-states')).toContainText('已暂停');
  state.lost=false;
  await confirm(page,'恢复规则');
  await expect(page.getByRole('dialog')).toContainText('操作已确认');
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  state.conflict=true;
  await confirm(page,'停止规则');
  await expect(page.getByRole('dialog')).toContainText('已拒绝');
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  state.revoked=true;
  await confirm(page,'暂停规则');
  await expect(page.getByRole('dialog')).toContainText('已拒绝');
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  await expect(page.locator('.obs-commands')).toContainText('当前仅可观察');
  expect(state.posts.map(p=>p.action)).toEqual(['PAUSE','RESUME','STOP','PAUSE']);
});
test('双分区交接保留旧责任，查证后按独立进度评估且不触发写入',async({page})=>{
  const options={};
  state.project=({items})=>{
    const row=handover(options);
    Object.assign(items[0],row,{frames:row.transfer.partitions.filter(p=>p.lastPosition)});
  };
  await login(page,'run&operation=op-1&group=G1');
  const report=page.getByRole('region',{name:'版本交接'});
  const shot=async name=>{
    if(evidence)await report.screenshot({path:evidence+'/'+name+'.png'});
  };
  await expect(report).toContainText('回退受限');
  await expect(report).not.toContainText('预计回退接续位置');
  await report.locator('summary').first().click();
  await expect(report).toContainText('原尝试 original-52');
  await expect(button(page,'回退版本')).toHaveCount(0);
  await shot('unsettled');
  options.confirmed=true;
  await button(page,'重查交接记录').click();
  await expect(report).toContainText('回执 receipt-52');
  await expect(report).not.toContainText('回退受限');
  await expect(report).toContainText('p0 从 54 开始');
  await expect(report).toContainText('p1 从 38 开始');
  const p0=report.locator('.line').filter({hasText:'pressure / p0'});
  await expect(p0).toContainText('53 · 仅更新状态');
  await expect(p0.locator('.next')).toHaveText('54');
  await expect(p0.getByText('55',{exact:true})).toBeVisible();
  await expect(report.locator('.line').filter({hasText:'pressure / p1'}).locator('.next')).toHaveText('38');
  await expect(button(page,'回退版本')).toHaveCount(0);
  await shot('positions');
  options.incompatible=true;
  await button(page,'刷新观测').click();
  await expect(report.getByRole('alert')).toContainText('逆向不兼容');
  await expect(report).not.toContainText('预计回退接续位置');
  await expect(report).toContainText('P061 来源绑定已变更');
  await expect(button(page,'回退版本')).toHaveCount(0);
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  await shot('blocked');
  expect(state.posts).toEqual([]);
});
test('版本兼容不代表授权，撤销激活权限或改变目标后不能继续确认',async({page})=>{
  let actions=[],to='V4';
  state.project=({items})=>Object.assign(items[0],{actions,latestVersion:to,
    transfer:{segments:[],commitSeq:'3',nextPosition:'23'},
    ACTIVATE:{from:'V3',to,affected:[],differences:[]}});
  await login(page,'run&operation=op-1&group=G1');
  const activate=button(page,'切换版本'),confirm=button(page,'核对并切换版本');
  await expect(page.locator('.obs-commands')).toContainText('上游依赖与状态格式兼容');
  await expect(activate).toHaveCount(0);
  actions=['ACTIVATE'];
  await button(page,'刷新观测').click();
  await activate.click();
  await expect(confirm).toBeEnabled();
  to='V5';
  await button(page,'刷新观测').click();
  await expect(confirm).toHaveCount(0);
  await activate.click();
  await expect(confirm).toBeEnabled();
  actions=[];
  await button(page,'刷新观测').click();
  await expect(confirm).toHaveCount(0);
  await expect(activate).toHaveCount(0);
  expect(state.posts).toEqual([]);
});
test('controlScope 失效意图不再可提交，离页后仍按原运行核对',async({page})=>{
  await login(page,'run&operation=op-1&group=G1&node=mean');
  await expect(page.locator('.observations .graph-node-selected')).toHaveAttribute('data-node-id','mean');
  await button(page,'暂停规则').click();
  state.epoch='8';
  await button(page,'刷新观测').click();
  await expect(button(page,'核对并暂停规则')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
  state.lost=true;
  await confirm(page,'暂停规则');
  await expect(button(page,'查证原请求')).toBeVisible();
  await button(page,'关闭').click();
  await button(page,'返回运行总览').click();
  await rows(page).nth(1).click();
  await expect(button(page,'停止规则')).toBeVisible();
  await button(page,'返回运行总览').click();
  await rows(page).first().click();
  await page.getByRole('button',{name:/查看请求/}).click();
  await button(page,'查证原请求').click();
  await expect(page.getByRole('dialog')).toContainText('操作已确认');
  expect(state.posts).toHaveLength(1);
  expect(state.verified).toEqual([state.posts[0].requestId]);
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  await button(page,'返回运行总览').click();
  state.instance='RUNNING';
  state.lost=false;
  await button(page,'刷新观测').click();
  await expect(rows(page).first()).toContainText('运行中');
  await rows(page).first().click();
  await confirm(page,'停止规则');
  await expect(page.locator('.obs-states')).toContainText('已停止');
  expect(state.posts.map(p=>p.action)).toEqual(['PAUSE','STOP']);
});
test('reconnect 阈值、首页共用摘要、停更、失联和重连、拒读清除',async({page})=>{
  await page.clock.install();
  await login(page,'home');
  await expect(rows(page).first()).toContainText('G1');
  await button(page,'运行监控').click();
  await page.getByLabel(/关注阈值/).fill('10');
  await expect(rows(page).first()).toContainText('优先关注');
  await button(page,'首页').click();
  await expect(rows(page).first()).toContainText('G3');
  await rows(page).first().click();
  await expect(page.locator('.observations:visible')).toContainText('优先关注');
  await button(page,'返回').click();
  state.stalled=true;
  await button(page,'刷新观测').click();
  await expect(page.locator('.obs-warning:visible')).toContainText('当前状态未知');
  await capture(page,'stale');
  state.stalled=false;
  state.failed=true;
  await button(page,'刷新观测').click();
  await expect(page.locator('.observations:visible')).toContainText('最后快照');
  await page.context().setOffline(true);
  await page.evaluate(()=>window.dispatchEvent(new Event('offline')));
  state.failed=false;
  const before=state.reads;
  await page.context().setOffline(false);
  await expect(page.locator('.observations:visible')).toContainText('观测时间');
  await page.clock.fastForward(5100);
  await expect.poll(()=>state.reads).toBe(before+2);
  state.denied=true;
  await button(page,'刷新观测').click();
  await expect(page.locator('.observations:visible')).toContainText('没有运行观测权限');
  await expect(rows(page)).toHaveCount(0);
});

test('运行图可定位，拖动和投放均不修改图或请求草稿写入',async({page})=>{
  const writes=[];
  page.on('request',request=>{
    if(request.method()!=='GET'&&request.url().includes('/graphs'))writes.push(request.method());
  });
  await login(page);
  await page.getByLabel('查询正式运行').fill('G1');
  await rows(page).click();
  const canvas=page.locator('.observations .graph-canvas');
  const selected=canvas.locator('.graph-node-selected');
  await expect(selected).toHaveAttribute('data-node-id','associate');
  const positions=()=>canvas.locator('.graph-node').evaluateAll(nodes=>nodes.map(n=>n.style.cssText));
  const prior=await positions();
  await selected.locator('button').dragTo(canvas,{targetPosition:{x:12,y:12}});
  const dataTransfer=await page.evaluateHandle(()=>{
    const transfer=new DataTransfer();
    transfer.setData('application/x-gewu-package','test');
    return transfer;
  });
  await canvas.dispatchEvent('drop',{dataTransfer});
  await expect(canvas.locator('.graph-port,[draggable=true]')).toHaveCount(0);
  expect(await positions()).toEqual(prior);
  expect(writes).toEqual([]);
});

// 只用当前投影能表达的字段。成员到期与等待周期是两个独立机组的样本，不能推断跨规则因果链。
function reviewRows({items}) {
  const [missing,period,receipt,partial]=items;
  Object.assign(missing,{title:'样例 · 机组压差均值',groupId:'GB20',eventId:'sample-15',
    reason:'P061 采样到期，等待有效读数',observedAt:'2026-12-20T04:00:15Z',history:[],delivery:'NONE',
    members:Array.from({length:40},(_,i)=>({assetId:'P'+(61+i).toString().padStart(3,'0'),
      state:i===0?'EXPIRED':'VALID',lastValidAt:i===0?'2026-12-20T04:00:00Z':'2026-12-20T04:00:12Z'}))});
  Object.assign(period,{title:'样例 · 看板转发',cause:'NONE',reason:'等待下一周期',nodeId:null,
    delivery:'NONE',deliveries:[],waitMillis:null});
  Object.assign(receipt,{title:'样例 · 看板转发',eventId:'sample-20',observedAt:'2026-12-20T04:00:20Z',
    commit:'COMMITTED',waitMillis:null,frames:receipt.frames.map(f=>({...f,state:'COMMITTED'}))});
  Object.assign(partial,{title:'样例 · 机组实时均温',nodeId:null});
}

test('摘要直达保留机组与回执范围，组合筛选按历史项恢复，失联不再确认状态',async({page})=>{
  await page.setViewportSize({width:1366,height:768});
  state.project=reviewRows;
  await login(page,'home');
  await expect(button(page,'已核实异常 2')).toBeVisible();
  await expect(button(page,'状态未知 1')).toBeVisible();
  await expect(rows(page).first()).toContainText('有效 39 · 到期 1');
  await expect(rows(page).nth(1)).toContainText('等待下一周期');
  await expect(rows(page).last()).toContainText('首因未知');
  await capture(page,'sample-home');
  await button(page,'等待成员的机组 1').click();
  await expect(page.getByLabel('关注范围')).toHaveValue('missing');
  await expect(rows(page)).toHaveCount(1);
  await expect(rows(page)).toContainText('GB20');
  await page.getByLabel('查询正式运行').fill('P061');
  await page.goBack();
  await button(page,'回执待查的机组 1').click();
  const query=page.getByLabel('查询正式运行');
  await expect(query).toHaveValue('');
  await expect(page.getByLabel('关注范围')).toHaveValue('receipt');
  await page.getByLabel('按实例状态筛选').selectOption('RUNNING');
  await page.getByLabel('按交付目标筛选').selectOption('B');
  await expect(rows(page)).toHaveCount(0);
  await page.getByLabel('按交付目标筛选').selectOption('A');
  const minute=await page.evaluate(()=>{
    const d=new Date('2026-12-20T04:00:20Z');
    return new Date(d.getTime()-d.getTimezoneOffset()*60000).toISOString().slice(0,16);
  });
  await page.getByLabel('观测开始时间').fill(minute);
  await page.getByLabel('观测结束时间').fill('2026-12-18T00:00');
  await expect(page.getByText('结束时间不能早于开始时间。')).toBeVisible();
  await page.getByLabel('观测结束时间').fill(minute);
  await query.fill('看板');
  await expect(rows(page)).toHaveCount(1);
  await expect(rows(page)).toContainText(minute.replace('T',' ')+':20');
  await rows(page).press('Enter');
  await expect(page).toHaveURL(/event=sample-20/);
  await button(page,'返回运行总览').click();
  await expect(page.getByLabel('按交付目标筛选')).toHaveValue('A');
  await expect(rows(page)).toBeFocused();
  await button(page,'清空筛选').click();
  await expect(rows(page)).toHaveCount(4);
  await page.goBack();
  await page.goBack();
  await expect(query).toHaveValue('看板');
  await expect(page.getByLabel('按实例状态筛选')).toHaveValue('RUNNING');
  await expect(page.getByLabel('按交付目标筛选')).toHaveValue('A');
  await expect(page.getByLabel('观测结束时间')).toHaveValue(minute);
  await expect(rows(page)).toBeFocused();
  await capture(page,'sample-list');
  await page.goBack();
  state.failed=true;
  await button(page,'刷新观测').click();
  await expect(button(page,'回执待查的机组 —')).toBeDisabled();
  await expect(rows(page).first()).toContainText('当前状态未知');
  await capture(page,'sample-offline');
  expect(state.posts).toEqual([]);
});

test('运行收藏锁定节点与事件，失联不得通过历史恢复实时状态，失效和撤权停止定位',async({page})=>{
  state.project=({items})=>Object.assign(items[0],{title:'样例 · 机组实时均温',eventId:'sample-old'});
  await login(page,'home');
  await rows(page).first().click();
  await page.locator('.observations [data-node-id="mean"] button').first().click();
  await expect(page).toHaveURL(/node=mean/);
  const address=page.url();
  await button(page,'收藏运行位置').click();
  await button(page,'返回').click();
  await button(page,'运行收藏').click();
  const link=page.locator('.run-visits .text-button').first();
  await expect(link).toContainText('运行版 V3 · mean');
  await link.press('Enter');
  await expect(page).toHaveURL(address);
  state.failed=true;
  await button(page,'刷新观测').click();
  await expect(button(page,'15 秒')).toBeDisabled();
  await expect(button(page,'暂停规则')).toHaveCount(0);
  await expect(page.locator('.obs-states')).toContainText('当前状态未知');
  state.failed=false;
  await button(page,'刷新观测').click();
  await expect(button(page,'15 秒')).toBeEnabled();
  await button(page,'返回').click();
  await expect(link).toBeFocused();
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(390);
  await link.evaluate(element=>element.scrollIntoView({block:'center'}));
  if (evidence) await page.screenshot({path:evidence+'/sample-pins.png'});
  await link.click();
  state.project=({items})=>Object.assign(items[0],{eventId:'sample-new'});
  await button(page,'刷新观测').click();
  await expect(page.locator('.observations:visible')).toContainText('原事件已失效');
  await expect(page.locator('.obs-version')).toHaveCount(0);
  await expect(button(page,'暂停观察')).toHaveCount(0);
  await expect(button(page,'暂停规则')).toHaveCount(0);
  await button(page,'查看该运行最新观测').click();
  await expect(page).toHaveURL(/event=sample-new/);
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
  await button(page,'暂停观察').click();
  await page.goBack();
  await expect(page.locator('.observations:visible')).toContainText('原事件已失效');
  await expect(button(page,'返回实时')).toHaveCount(0);
  await page.goBack();
  await expect(page.locator('.run-visits')).toContainText('原事件已失效');
  await expect(page.locator('.run-visits')).not.toContainText('sample-old');
  state.denied=true;
  await button(page,'刷新观测').click();
  await expect(page.locator('.run-visits')).toHaveCount(0);
  state.denied=false;
  await button(page,'刷新观测').click();
  await expect(rows(page)).toHaveCount(4);
  await expect(page.locator('.run-visits')).toHaveCount(0);
  expect(state.posts).toEqual([]);
});

test('capture 服务限时取样按原节点停止，撤权清除，冻结不发运行命令',async({page})=>{
  state.project=data=>{
    const row=data.items[0]=pressureRun();
    Object.assign(row,{graphRevision:'3',planFingerprint:'sha256:'+'1'.repeat(64)});
    row.nodes.find(n=>n.nodeId==='mean').captureAvailable=true;
  };
  const calls=[];
  let revoked=false;
  state.capture=({target,windowId,stop})=>{
    calls.push({target,windowId,stop});
    return {windowId:'window-1',reason:stop?'STOPPED':revoked?'REVOKED':'ACTIVE',
      sample:stop||revoked?null:{position:String(calls.length),
        row:{sourceNodeId:'input',assetId:'P061',atMillis:16000,values:{inlet:0.5,outlet:0.9}}}};
  };
  await login(page);
  await rows(page).filter({hasText:'GB20'}).click();
  await page.locator('.graph-node[data-node-id="mean"] button').click();
  const proof=page.getByRole('region',{name:'节点证据'});
  await button(page,'限时取样').click();
  await expect(proof).toContainText('取样中 · 1 条');
  expect(calls[0].target).toMatchObject({operationId:'pressure-run',eventId:'pressure-20',groupId:'GB20',nodeId:'mean'});
  await button(page,'停止取样').click();
  await expect(button(page,'转隔离试算')).toBeVisible();
  await expect.poll(()=>calls.at(-1).stop).toBe(true);
  await capture(page,'capture-stop');
  await button(page,'转隔离试算').click();
  await expect(proof).toContainText('隔离运行 isolated-scope');
  expect(state.trial).toMatchObject({base:{graphRevision:'3'},selectedNodeId:'mean',candidate:null,
    startMillis:15999,endMillis:16000,rows:[{assetId:'P061',values:{inlet:0.5,outlet:0.9}}]});
  expect(state.trial).not.toHaveProperty('operationId');
  await capture(page,'capture-trial');
  await button(page,'限时取样').click();
  await expect(proof).toContainText('取样中 · 1 条');
  revoked=true;
  await expect(proof).toContainText('取样权限已撤销，样本已清除 · 0 条');
  await expect(button(page,'转隔离试算')).toHaveCount(0);
  await capture(page,'capture-revoked');
  revoked=false;
  await button(page,'限时取样').click();
  await expect(proof).toContainText('取样中 · 1 条');
  await button(page,'暂停观察').click();
  await expect.poll(()=>calls.at(-1).stop).toBe(true);
  await expect(button(page,'限时取样')).toBeDisabled();
  expect(state.posts).toEqual([]);
});

test('backlog-archive 分钟定位和固定证据，精确截止与负载峰值分开',async({page})=>{
  const archive=archiveFixture();
  state.project=data=>{data.commitArchive=archive;};
  await page.setViewportSize({width:1366,height:768});
  await login(page);
  await page.getByText(/查看历史提交积压/).click();
  const panel=page.locator('.archive');
  const slider=panel.getByRole('slider');
  await slider.press('Home');
  await expect(slider).toHaveValue('0');
  await panel.locator('.bars button').nth(9).click();
  await expect(slider).toHaveValue('9');
  await button(panel,'定位全程峰值').click();
  await expect(slider).toHaveValue('26');
  for (const value of ['26 分 33.000231 秒','56,850 条','56,650 条','200 条','6,600 条','来源前 54','提交前 6,446','提交后 100'])
    await expect(panel).toContainText(value);
  await button(panel,'固定采样证据').click();
  await expect(slider).toBeDisabled();
  state.reconciliation={peak:{...archive.minutes[26]},deadline:archive.deadline,
    displayed:await panel.getByRole('region',{name:'历史采样对账'}).innerText()};
  await button(page,'刷新观测').click();
  await expect(slider).toHaveValue('26');
  await capture(page,'archive');
  archive.minutes[26].B='7908101';
  await button(page,'刷新观测').click();
  await expect(panel).toContainText('原采样已变化');
  await expect(slider).toBeEnabled();
  state.denied=true;
  await button(page,'刷新观测').click();
  await expect(panel).toHaveCount(0);
  expect(state.posts).toEqual([]);
});

async function openManaged(page,name){
  state.sample=name;
  state.project=data=>{data.items[0]=managedRun(state.sample);};
  await login(page);
  await rows(page).filter({hasText:'受管接续演练'}).click();
  return page.getByRole('region',{name:'受管版本交接'});
}

test('采样查证 只读原计划，失权、错修订与旧实例均不能复用定位',async({page})=>{
  const plan={graphId:'temperature',graphRevision:'3',planFingerprint:'sha256:'+'f'.repeat(64)};
  const version={graphRevision:'3',planFingerprint:plan.planFingerprint,version:'V3',groupId:'G1',
    members:['P101'],targets:['A R7'],id:'run-1',changes:[],snapshotRevision:'1'};
  let operation='op-1',denied=false;
  state.project=data=>Object.assign(data.items[0],plan);
  const calls=[];
  await page.route('**/graphs/temperature/revisions/*/scenario-publication',route=>{
    calls.push(route.request().method());
    return denied?route.fulfill({status:403,json:{code:'SAMPLING_PUBLICATION_DENIED'}}):route.fulfill({json:plan});
  });
  await page.route('**/point-rules/temperature**',route=>{
    const req=route.request();
    calls.push(req.method());
    return route.fulfill({json:req.url().endsWith('/commands/start')?
      {...plan,action:'START',requestId:'start',phase:'CONFIRMED',reason:null,
        controlRevision:'3',instance:'RUNNING',revision:'4',effectiveOperation:operation}:
      {graphId:'temperature',controlRevision:'4',instance:'RUNNING',ownerEpoch:'7',actions:[],
        operationId:'op-1',run:version,published:version}});
  });
  await login(page);
  await page.getByText('采样发布与启动查证',{exact:true}).click();
  const panel=page.getByRole('region',{name:'采样发布查证'});
  const query=button(panel,'核对采样修订'),link=button(panel,'查看对应运行');
  await panel.getByLabel('采样规则标识').fill('temperature');
  await panel.getByLabel('保存修订').fill('3');
  await panel.getByLabel('原命令请求号').fill('start');
  await query.click();
  await expect(link).toBeVisible();
  operation='old';
  await query.click();
  await expect(panel).toContainText('启动实例 old');
  await expect(link).toHaveCount(0);
  await panel.getByLabel('保存修订').fill('4');
  await expect(panel).not.toContainText('启动已确认');
  await query.click();
  await expect(panel).toContainText('无法核对采样记录');
  denied=true;
  await query.click();
  await expect(panel).toContainText('缺少发布许可');
  await expect(link).toHaveCount(0);
  expect(calls).toEqual(Array(8).fill('GET'));
  expect(state.posts).toEqual([]);
});

test('受管中断 刷新撤下同版本旧曲线，保留父级停止，未授权时不补操作',async({page})=>{
  const data=structuredClone(stageSample);
  for(const {progress:p} of data.items){
    p.window.context.graph.spaceId=p.compute.spaceId='plant';
    for(const a of p.window.attempts)a.original.spaceId='plant';
    p.source=p.backup=null;
  }
  let interrupted=false,writable=true;
  state.project=payload=>{
    const item=payload.items[0];
    payload.items=[{...item,operationId:'replay',runScope:'replay',graphId:'temperature',graphRevision:'8',
      version:'v1',latestVersion:'v1',eventId:null,nodeId:null,waitMillis:null,actions:writable?['STOP']:[],
      history:[],frames:[],queues:[],deliveries:[],recovery:[],sources:[],members:[],nodes:[],edges:[],
      cause:'WAITING_INPUT',calculation:'WAITING',delivery:'NONE',commit:'NONE',
      ...(interrupted?{calculation:'INTERRUPTED',cause:'MANAGED_INTERRUPTED',managedRevision:'2'}:{})}];
  };
  await page.route('**/runs/replay/progress?**',route=>route.fulfill({json:data}));
  await login(page);
  const panel=page.getByRole('region',{name:'运行阶段查询'});
  await panel.getByLabel('分段观测运行 ID').fill('replay');
  await button(panel,'查询分段进度').click();
  await expect(panel.getByRole('slider')).toHaveCount(1);
  await expect(rows(page)).toContainText('等待输入');
  interrupted=true;
  await button(page,'刷新观测').click();
  await expect(rows(page)).toContainText('受管计算已中断');
  await expect(panel.getByRole('slider')).toHaveCount(0);
  await button(panel,'查询分段进度').click();
  await expect(panel).toContainText('已撤下中断前的分段快照');
  await expect(panel.getByRole('slider')).toHaveCount(0);
  await rows(page).click();
  await expect(button(page,'停止规则')).toBeEnabled();
  await expect(page.getByRole('region',{name:'运行诊断',exact:true})).toContainText('受管计算已中断');
  writable=false;
  await button(page,'刷新观测').click();
  await expect(button(page,'停止规则')).toHaveCount(0);
  expect(state.posts).toEqual([]);
});

test('采样查证 分段头与目标累计按时刻读取，缺测保留空值，失权清空',async({page})=>{
  const data=structuredClone(stageSample);
  for(const {progress:p} of data.items){
    p.window.context.graph.spaceId=p.compute.spaceId='plant';
    for(const a of p.window.attempts)a.original.spaceId='plant';
    p.source=p.backup=null;
  }
  Object.assign(data.items[1].progress.compute,{computeNanos:null,commitNanos:0});
  const calls=[];
  await page.route('**/runs/replay/progress?**',route=>{
    calls.push(route.request().method());
    return calls.length===1?route.fulfill({json:data}):route.fulfill({status:403,json:{code:'ACCESS_DENIED'}});
  });
  await login(page);
  const panel=page.getByRole('region',{name:'运行阶段查询'});
  await panel.getByLabel('分段观测运行 ID').fill('replay');
  const query=button(panel,'查询分段进度');
  await query.click();
  const summary=panel.getByRole('group',{name:'分区提交与目标确认'});
  await expect(summary).toContainText('mean / p0');
  await expect(summary).toContainText('计算头 42');
  await expect(summary).toContainText('目标 B · 绑定 3 · 累计确认 1 笔');
  await expect(panel).toContainText('计算耗时 未提供');
  await expect(panel).toContainText('提交耗时 0 ns');
  await expect(panel).toContainText('备份 未观测');
  await panel.getByRole('slider').press('Home');
  await expect(summary).toContainText('目标 B · 绑定 3 · 累计确认 0 笔');
  await query.click();
  await expect(panel).toContainText('无权访问');
  await expect(summary).toHaveCount(0);
  expect(calls).toEqual(['GET','GET']);
  expect(state.posts).toEqual([]);
});

test('采样查证 回放独立备份原件，保留原空间、设备位置和目标身份',async({page},info)=>{
  const {progress,raw}=backupSample;
  const {spaceId,runId}=progress.items[0].progress.compute;
  expect(raw.reception).toBe(false);
  const base='/api/control/spaces/'+spaceId+'/runs';
  const calls=[];
  // 空摘要只提供查询入口。分段观测来自同一份留存原件，绝不拼入其他真实运行。
  await page.route(origin+'/api/**',route=>{
    const req=route.request(),path=new URL(req.url()).pathname;
    calls.push(req.method());
    if(path.endsWith('/operator-access')){
      return route.fulfill({json:{spaceId,actorId:'observer',graphWrite:false,upload:false,manage:false}});
    }
    if(path===base)return route.fulfill({json:{...projection(++state.seq),spaceId,items:[]}});
    if(path===base+'/'+runId+'/progress')return route.fulfill({json:progress});
    return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
  });
  await page.goto(origin+'/?space='+spaceId+'&view=run');
  await page.locator('#credential').fill('M'.repeat(40));
  await button(page,'连接工作台').click();
  const panel=page.getByRole('region',{name:'运行阶段查询'});
  await panel.getByLabel('分段观测运行 ID').fill(runId);
  await button(panel,'查询分段进度').click();
  const select=panel.getByLabel('选择分区与分支');
  await expect(select.locator('option')).toHaveCount(5);
  for(const {progress:p} of progress.items){
    const node=p.window.context.nodeId;
    const option=select.locator('option').filter({hasText:p.compute.stageId+' / p0'});
    await select.selectOption(await option.getAttribute('value'));
    await expect(panel).toContainText(node+' / p0');
    await expect(panel).toContainText('备份 已启用 · 最近提交 '+new Date(Number(raw.backup.committedAtMillis)).toISOString());
    await expect(panel).toContainText('正式接收和目标确认需分别核对');
    if(node==='source'){
      await expect(panel).toContainText('设备 D101 · 来源分区 0 · 下一位置 2');
      await panel.screenshot({path:info.outputPath('backup-replay.png')});
    }
    for(const a of p.window.attempts)await expect(panel).toContainText('原尝试 '+a.original.attemptId);
  }
  expect(calls.every(method=>method==='GET')).toBe(true);
});

test('managed-http 决定时版本与撤权现状分开，404 和 503 不重发，失权清空',async({page})=>{
  state.managedCalls=[];
  await login(page);
  await page.getByText('受管运行与原命令查证',{exact:true}).click();
  const panel=page.getByRole('region',{name:'受管运行查证'});
  await panel.getByLabel('规则标识').fill('pump');
  await panel.getByLabel('运行标识').fill('http-run');
  const request=panel.getByLabel('原请求号');
  const lookup=button(panel,'查证原意向');
  const confirm=button(panel,'确认受管命令');
  await expect(lookup).toBeDisabled();
  await button(panel,'查询受管状态').click();
  await expect(panel).toContainText('计算已中断');
  await request.fill('missing');
  await lookup.click();
  await expect(panel).toContainText('启动 · 已确认');
  await expect(panel).toContainText('决定时修订 1');
  await expect(panel).toContainText('当前版本 v1 · 控制修订 2');
  await expect(panel).toContainText('继承提交序号 0');
  await expect(confirm).toBeDisabled();
  if(evidence)await panel.screenshot({path:evidence+'/managed-http.png'});
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  for(const id of ['unknown','unseen']){
    await request.fill(id);
    await expect(panel).not.toContainText('已确认');
    await lookup.click();
    await expect(panel).toContainText('结果未知');
    await expect(panel).toContainText('计算已中断');
    await expect(confirm).toBeDisabled();
  }
  state.blocked=true;
  await request.fill('missing');
  await lookup.click();
  await expect(panel).toContainText('无权访问');
  await expect(panel).not.toContainText('决定时修订');
  await expect(panel).not.toContainText('继承提交序号');
  expect(state.managedCalls.map(([method,path])=>[method,path.split('/').at(-1)])).toEqual(
    ['http-run','missing','http-run','unknown','http-run','unseen','http-run','missing','http-run'].map(id=>['GET',id]));
});

test('managed-move 运行与交接往返、未知只认原请求、保留旧责任且无写命令',async({page})=>{
  const panel=await openManaged(page,'lost');
  const stage=page.getByRole('region',{name:'分段积压诊断'});
  await button(stage,'定位全程峰值').click();
  await expect(stage).toContainText('04:00:16 · 320 条');
  const original=page.url();
  const link=button(page,'核对版本交接');
  await link.click();
  await expect(panel).toBeFocused();
  await expect(panel).toContainText('同版搬移 · 结果未知');
  await expect(panel).toContainText('原请求 move');
  const refresh=button(panel,'刷新观测核对原请求');
  state.sample='stale';
  await refresh.click();
  await expect(panel).toContainText('本次观测未返回同一命令');
  state.sample='move';
  await refresh.click();
  await expect(panel).toContainText('同版搬移 · 已确认');
  await expect(panel).toContainText('report / p0 → worker2');
  await expect(refresh).toHaveCount(0);
  await panel.getByRole('button',{name:/定位 report.*告警 A1、窗口 W1、交付未结/}).click();
  const first=panel.locator('article').first();
  await expect(first).toBeFocused();
  await expect(first).toContainText('worker2 · 代次 2');
  await expect(first).toContainText('原尝试标识及目标未提供');
  await expect(panel.locator('article').last()).toContainText('worker1 · 代次 1');
  if(evidence)await panel.screenshot({path:evidence+'/managed-move.png'});
  await button(panel,'返回运行诊断').click();
  await expect(link).toBeFocused();
  await expect(page).toHaveURL(original);
  await expect(stage).toContainText('04:00:16 · 320 条');
  await button(page,'返回运行总览').click();
  await expect(rows(page).filter({hasText:'受管接续演练'})).toBeFocused();
  expect(state.posts).toEqual([]);
  expect(state.checks).toEqual([]);
});

test('managed-refusal 旧责任、计算未知与日历拒绝分开，改版后旧位置失效',async({page})=>{
  const panel=await openManaged(page,'alarm');
  await expect(panel).toContainText('旧版仍负责未恢复告警');
  for(const [sample,message] of Object.entries({unknownCommit:'原宿主核对原批',denied:'授权已变化',
    window:'未定稿窗口',delivery:'尚未结清',calendar:'节点 meter 的自然日没有共同边界'})){
    state.sample=sample;
    await button(page,'刷新观测').click();
    await expect(panel).toContainText(message);
    await expect(panel).toContainText('已拒绝');
    await expect(panel).not.toContainText('结果未知');
  }
  if(evidence)await panel.screenshot({path:evidence+'/managed-calendar.png'});
  state.sample='merge';
  await button(page,'刷新观测').click();
  await expect(page.getByText(/原运行实例已失效/)).toBeVisible();
  await expect(panel).toHaveCount(0);
  await button(page,'返回运行总览').click();
  await rows(page).filter({hasText:'受管接续演练'}).click();
  await expect(panel).toContainText('运行版 v2');
  await expect(panel.locator('article')).toHaveCount(1);
  await expect(panel).toContainText('16 个键');
  expect(state.posts).toEqual([]);
});

test('managed-reverse 回退新版本核对原点、历史拒绝、撤权与缺失记录',async({page})=>{
  const panel=await openManaged(page,'rollback');
  await expect(panel).toContainText('回退 · 已确认');
  await expect(panel).toContainText('运行版 v3 · 控制修订 4');
  await expect(panel.locator('article')).toHaveCount(2);
  for(const part of await panel.locator('article').all()){
    await expect(part).toContainText('原点提交序号 0');
    await expect(part).toContainText('通道 in 接续位置 10');
  }
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  state.sample='history';
  await button(page,'刷新观测').click();
  await expect(panel).toContainText('决定时运行版 v1 · 修订 1');
  await expect(panel).toContainText('运行版 v3 · 控制修订 4');
  state.sample='stop';
  await button(page,'刷新观测').click();
  await expect(panel).toContainText('计算已中断');
  await expect(panel).toContainText('不生成告警恢复');
  state.project=data=>{data.items[0]={...managedRun('stop'),actions:['STOP','PAUSE'],managedTransfer:null};};
  await button(page,'刷新观测').click();
  await expect(panel).toContainText('无法核对');
  await expect(page.locator('.obs-commands')).toHaveCount(0);
  state.denied=true;
  await button(page,'刷新观测').click();
  await expect(panel).toHaveCount(0);
  await expect(page.getByText('没有运行观测权限。').first()).toBeVisible();
  expect(state.posts).toEqual([]);
});

test('backlog-compute 定位计算、观测最老等待与业务等待，返回原版并处理采样失效',async({page})=>{
  const run=stagedRun();
  state.project=data=>{data.items[0]=run;};
  await page.setViewportSize({width:1366,height:768});
  await login(page);
  const item=rows(page).filter({hasText:'提交积压演练'});
  await expect(item).toContainText('计算提交 120 条，最老 2,100 ms');
  await item.click();
  const original=page.url();
  const panel=page.getByRole('region',{name:'分段积压诊断'});
  await expect(panel).toContainText('业务等待');
  await expect(panel).toContainText('平台延迟');
  await button(panel,'定位全程峰值').click();
  await expect(panel).toContainText('04:00:16 · 320 条');
  await capture(page,'compute');
  await page.getByLabel('趋势指标').selectOption('age');
  await button(panel,'定位全程峰值').click();
  await expect(panel).toContainText('04:00:20 · 2,100 ms');
  await panel.getByRole('button',{name:/原始备份/}).click();
  await panel.getByRole('slider').press('Home');
  await expect(panel).toContainText('未提供');
  await expect(panel).toContainText('缺少依据');
  await button(panel,'定位节点 input').click();
  await expect(page).toHaveURL(/node=input/);
  await expect(page.locator('.graph-node-selected button:visible')).toBeFocused();
  await page.goBack();
  await expect(page).toHaveURL(original);
  await expect(page.locator('.graph-node-selected:visible')).toHaveAttribute('data-node-id','mean');
  await expect(page.locator('.obs-version')).toContainText('正式运行版 V3');
  await expect(panel.getByRole('slider')).toHaveValue('0');
  run.stageCurve.points.shift();
  await button(page,'刷新观测').click();
  await expect(panel).toContainText('原采样不再可见');
  run.version='V4';
  await button(page,'刷新观测').click();
  await expect(page.getByText(/原运行实例已失效/)).toBeVisible();
  await expect(panel).toHaveCount(0);
  expect(state.posts).toEqual([]);
});

test('backlog-target 慢目标只查原尝试，归属不变且失权清空',async({page})=>{
  let confirmed=false;
  state.project=data=>{data.items[0]=stagedRun({slow:true,confirmed});};
  await login(page);
  await rows(page).filter({hasText:'慢目标演练'}).click();
  const panel=page.getByRole('region',{name:'分段积压诊断'});
  const a=panel.getByRole('button',{name:/目标 A/}),b=panel.getByRole('button',{name:/目标 B/});
  await expect(a).toContainText('无等待');
  await expect(b).toContainText('外部等待');
  await expect(b).toHaveAttribute('aria-pressed','true');
  await a.click();
  await expect(panel).toContainText('已确认 5,000 · 待发送 0 · 回执未知 0');
  await b.click();
  await expect(panel).toContainText('04:00:20 · 490 条');
  await expect(panel).toContainText('已确认 4,510 · 待发送 489 · 回执未知 1');
  state.before=await panel.locator('p').innerText();
  await button(panel,'定位节点 output').click();
  await capture(page,'slow');
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
  await button(panel,'定位节点 output').click();
  const selected=page.locator('.graph-node-selected:visible');
  await expect(selected).toHaveAttribute('data-node-id','output');
  await expect(selected.locator('button')).toBeFocused();
  if (evidence) {
    // 取完整窄屏分段区域时增加可见高度，避免固定底栏叠在跨屏的拼接截图中。
    await page.setViewportSize({width:390,height:1200});
    await panel.evaluate(el=>el.scrollIntoView({block:'start'}));
    await panel.screenshot({path:evidence+'/mobile.png'});
    await page.setViewportSize({width:390,height:844});
  }
  await button(page,'查询原回执').click();
  await expect(page.locator('.obs-targets')).toContainText('已确认回执 receipt-B');
  expect(state.checks).toHaveLength(1);
  expect(state.checks[0]).toMatchObject({attemptId:'B-4511',targetId:'B',version:'V3',ownerEpoch:'7',
    runScope:'run-2',groupId:'GB20',bindingVersion:'7'});
  confirmed=true;
  await button(page,'刷新观测').click();
  await expect(b).toContainText('489');
  await expect(panel).toContainText('已确认 4,511 · 待发送 489 · 回执未知 0');
  state.after=await panel.locator('p').innerText();
  await a.click();
  await expect(panel).toContainText('已确认 5,000 · 待发送 0 · 回执未知 0');
  await expect(a).toContainText('无等待');
  await expect(button(page,'查询原回执')).toHaveCount(0);
  state.denied=true;
  await button(page,'刷新观测').click();
  await expect(panel).toHaveCount(0);
  await expect(page.locator('.obs-targets')).toHaveCount(0);
  await expect(page.getByText('没有运行观测权限。').first()).toBeVisible();
  expect(state.checks).toHaveLength(1);
  expect(state.posts).toEqual([]);
});

test('backlog-expiry 主动停止后仍按原期限清除，服务到期、换修订和失权均撤下',async({page})=>{
  await page.clock.install();
  const run=stagedRun();
  const node=run.nodes.find(n=>n.nodeId==='mean');
  node.captureAvailable=true;
  state.project=data=>{data.items[0]=run;};
  let reason='ACTIVE';
  state.capture=({windowId,stop})=>({windowId:windowId??'capture',reason:stop?'STOPPED':reason,
    sample:windowId||reason!=='ACTIVE'?null:{position:'1',row:{sourceNodeId:'input',assetId:'P061',atMillis:16000,
      values:{inlet:0.5,outlet:0.9}}}});
  await login(page);
  await rows(page).filter({hasText:'提交积压演练'}).click();
  const proof=page.getByRole('region',{name:'节点证据'});
  const trial=button(proof,'转隔离试算');
  async function start() {
    await button(proof,'限时取样').click();
    await expect(proof).toContainText('取样中 · 1 条');
  }
  await start();
  await button(proof,'停止取样').click();
  await expect(trial).toBeVisible();
  await page.clock.fastForward(15001);
  await expect(proof).toContainText('样本已清除 · 0 条');
  await expect(trial).toHaveCount(0);
  await capture(page,'expired');
  await start();
  reason='EXPIRED';
  await page.clock.fastForward(1100);
  await expect(proof).toContainText('样本已清除 · 0 条');
  reason='ACTIVE';
  await start();
  run.graphRevision=run.stageCurve.context.graphRevision='4';
  await button(page,'刷新观测').click();
  await expect(proof).toContainText('0 条');
  await start();
  node.captureAvailable=false;
  await button(page,'刷新观测').click();
  await expect(button(proof,'限时取样')).toBeDisabled();
  await expect(trial).toHaveCount(0);
  await expect(proof).not.toContainText('取样中');
  await capture(page,'revoked');
  expect(state.posts).toEqual([]);
});
