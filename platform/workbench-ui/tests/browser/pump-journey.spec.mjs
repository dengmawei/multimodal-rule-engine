import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir,readFile,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {at,directorySample} from '../acceptance/pump-journey/sample.mjs';
import {observations,pointObservation} from '../acceptance/pump-journey/observations.mjs';
import {bindComparison,bindResults,startJourney} from '../acceptance/pump-journey/bridge.mjs';

const linked=process.env.PUMP_JOURNEY_LINKED==='1';
const evidence=process.env.PUMP_JOURNEY_EVIDENCE;
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const rows=page=>page.locator('button.obs-row:visible');
const spaceId='plant-a';
let vite,origin;

test.beforeAll(async()=>{
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://127.0.0.1:'+vite.httpServer.address().port;
  if (evidence) await mkdir(evidence,{recursive:true});
});
test.afterAll(async()=>{await vite?.close();});
async function capture(page,name) {
  if (evidence) await page.screenshot({path:join(evidence,name+'.png'),fullPage:true,animations:'disabled'});
}

async function connect(page,target) {
  await page.goto(origin+'/?space='+spaceId+'&view='+target);
  await page.locator('#credential').fill('W'.repeat(40));
  await button(page,'连接工作台').click();
}

// 只拦截页面协议。写入仅允许补绑及保存草稿，运行和订阅全过程只读。
async function serve(page,mode) {
  const {data,catalog}=directorySample(mode);
  const graphId='U',title='同泵压差生产';
  const state={data,writes:[],checks:[],answers:[],errors:[],sequence:0,confirmed:false};
  page.on('pageerror',e=>state.errors.push(e.message));
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://localhost:54000'}}));
  await page.route(origin+'/api/**',async route=>{
    const req=route.request(),url=new URL(req.url()),path=url.pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    expect(req.headers().authorization).toBe('Bearer '+'W'.repeat(40));
    expect(path).toContain('/spaces/'+spaceId+'/');
    if (req.method()!=='GET') {
      state.writes.push(req.method()+' '+path);
      const body=req.postDataJSON();
      if (path.endsWith('/assets/bindings')) {
        const {id,expectedRevision,businessPointId,...binding}=body;
        expect([id,expectedRevision,businessPointId]).toEqual(['P061','2','P061.inlet']);
        expect(binding).toEqual({...catalog.points[0],stream:catalog.stream.ref});
        const asset=data.assets.find(a=>a.assetId===id);
        asset.points[0].binding={...binding,bindingRevision:'1'};
        asset.revision='3';
        data.directoryRevision='10';
        return send({spaceId,id,revision:'3'});
      }
      if (path.endsWith('/graphs/U/saves')) {
        expect(body.expectedRevision).toBe('1');
        state.editor=JSON.parse(body.editorStateJson);
        return send({graphId,operationId:'saved',saveId:body.saveId,expectedRevision:'1',
          resultRevision:'2',phase:'COMMITTED',analysisState:'PARTIAL',reason:null,waitingCode:null});
      }
      return send({code:'FORBIDDEN'},403);
    }
    const revision=state.editor?'2':'1';
    if (path.endsWith('/operator-access')) return send({actorId:'writer',spaceId,upload:false,manage:false,graphWrite:true});
    if (path.endsWith('/acquisition/catalog')) {
      expect(url.searchParams.get('parserRevision')).toBe(mode==='local'?'1':'2');
      return send(catalog);
    }
    if (path.endsWith('/catalog')) return send({items:[],nextAfter:null});
    if (path.endsWith('/assets')) return send(data);
    if (path.endsWith('/graph-directory')) return send({items:[{graphId,title,revision,analysisState:'PARTIAL'}],nextAfter:null});
    if (path.endsWith('/graphs/U')) return send({graphId,title,revision,graphJson:'{"nodes":[],"edges":[]}',
      editorStateJson:JSON.stringify(state.editor??{}),analysis:{status:'PARTIAL',diagnostics:[],nodes:[]}});
    if (path.endsWith('/point-rules/U')) return send({graphId,controlRevision:'0',ownerEpoch:'0',
      actions:[],instance:'IDLE',published:null,run:null,reason:null});
    if (path.endsWith('/runs')) {
      const items=state.editor?observations(mode,data,state.editor.pressureScope,state.confirmed):[];
      if (state.result) bindResults(items,state.result,state.confirmed?state.answers.at(-1):null);
      if (state.sample!=null) bindComparison(items[2],state.result.comparison,state.sample);
      return send({spaceId,sequence:String(++state.sequence),observedAt:at(20000+state.sequence),fresh:true,items});
    }
    if (path.endsWith('/runs/'+mode+'-H/deliveries')) {
      const query=Object.fromEntries(url.searchParams);
      state.checks.push(query);
      if (state.bridge) {
        const answer=await state.bridge.exchange(query);
        state.answers.push(answer);
        return send({...query,...answer});
      }
      return send({...query,...state.checks.length===1?{state:'UNKNOWN'}:{state:'ACKNOWLEDGED',receiptId:'receipt-B'}});
    }
    return send({code:'NOT_FOUND'},404);
  });
  return state;
}

for (const mode of ['local','hybrid']) test(mode+' 百泵补绑、三条运行与原回执查证',async({page})=>{
  test.setTimeout(linked?180000:60000);
  await page.setViewportSize({width:1440,height:1000});
  const state=await serve(page,mode);
  const shot=name=>capture(page,mode+'-'+name);
  await connect(page,'graph');
  await page.locator('.rule-row').click();
  await button(page,'批量应用').click();
  const box=page.getByRole('dialog');
  for (const group of ['GA20','GB20']) await box.getByLabel(group+' ·').check();
  await expect(box.locator('.summary')).toContainText('98 台符合');
  await expect(box).toContainText('缺入口');
  await expect(box).toContainText('直报压差');
  await expect(button(box,'核对 1 份方案')).toBeDisabled();
  await shot('missing');
  await button(box,'快捷补绑').click();
  await expect(box).toContainText('D061.inlet → P061.inlet');
  await box.getByLabel(/确认此设备字段用于/).check();
  await button(box,'确认绑定').click();
  await expect(box.locator('.summary')).toContainText('99 台符合');
  await expect(button(box,'核对 1 份方案')).toBeDisabled();
  await button(box,'排除 P062').click();
  await button(box,'核对 1 份方案').click();
  await expect(box).toContainText('生产 99 台 · 198 项绑定');
  await expect(box).toContainText('消费 60 / 40 台');
  await shot('scope');
  await button(box,'确认范围并写入草稿').click();
  await button(page,'保存草稿').click();
  await expect.poll(()=>state.editor?.pressureScope.members.length).toBe(99);
  const scope=state.editor.pressureScope;
  expect(scope.excluded).toEqual(['P062']);
  const ids=Array.from({length:100},(_,i)=>'P'+String(i+1).padStart(3,'0'));
  expect(scope.members.map(r=>r.id)).toEqual(ids.filter(id=>id!=='P062'));
  for (const member of scope.members) expect(member.points).toEqual([[member.id+'.inlet','1'],[member.id+'.outlet','1']]);

  if (linked) {
    // 两个样本的来源组名与缺绑方向不同。跨样本核对生产成员、业务点和绑定修订，流声明仍按各自模式解析。
    let production=scope;
    if (process.env.PUMP_BATCH_SCOPE) {
      production=JSON.parse(await readFile(process.env.PUMP_BATCH_SCOPE,'utf8'));
      const bindings=value=>value.members.map(({id,points})=>({id,points}));
      expect(bindings(production)).toEqual(bindings(scope));
      expect(production.excluded).toEqual(scope.excluded);
      expect(production.plans.flatMap(plan=>plan.members)).toEqual(scope.plans.flatMap(plan=>plan.members));
    }
    state.bridge=startJourney(mode);
    page.once('close',()=>state.bridge.close());
    state.result=await state.bridge.exchange(production);
    state.sample=0;
  }
  await connect(page,'home');
  await expect(button(page,'运行中实例 3')).toBeVisible();
  await button(page,'运行中实例 3').click();
  await expect(rows(page)).toHaveCount(4);
  const coverage=page.locator('.obs-coverage');
  const proof=page.getByRole('region',{name:'节点证据'});
  const targets=page.locator('.obs-targets');
  const open=async text=>rows(page).filter({hasText:text}).click();
  const back=async()=>button(page,'返回运行总览').click();
  if (linked) {
    await open('机组平均压差 · GB20');
    await expect(proof).toContainText('0.7975 MPa');
    await button(page,'限时取样').click();
    await expect(proof).toContainText('取样中 · 1 条');
    state.sample=1;
    await button(page,'刷新观测').click();
    await expect(proof).toContainText('取样中 · 2 条');
    await expect(proof).toContainText('短样本隔离对比 · 样本断言通过 · 2 条',{timeout:20000});
    await shot('comparison');
    await back();
    state.sample=null;
    await button(page,'刷新观测').click();
  }
  await open('同泵压差生产');
  await expect(coverage).toContainText('99 / 99');
  await expect(page.locator('.obs-evidence')).toContainText(state.data.assets[0].points[0].binding.stream.sourceInstanceId);
  await shot('producer');
  await back();
  await open('机组平均压差 · GA20');
  await button(page,'15 秒').click();
  await expect(coverage).toContainText('60 / 60');
  await back();
  await open('机组平均压差 · GB20');
  await button(page,'14.999 秒').click();
  await expect(coverage).toContainText('40 / 40');
  await expect(proof).toContainText('0.7975 MPa');
  await button(page,'15 秒').click();
  await expect(coverage).toContainText('39 / 40');
  await expect(page.locator('.obs-members')).toContainText('P061 · 到期');
  await button(page,'查看全部 40 条读数').click();
  await expect(page.locator('.obs-members')).toContainText('P062 · 有效');
  await button(page,'收起成员').click();
  await expect(proof).not.toContainText('MPa');
  await shot('expired');
  await button(page,'16 秒').click();
  await expect(coverage).toContainText('40 / 40');
  await expect(proof).toContainText('0.79 MPa');
  await shot('recovered');
  await back();
  await page.getByLabel('按交付目标筛选').selectOption('B');
  await expect(rows(page)).toHaveCount(1);
  await open('看板转发');
  await expect(page).toHaveURL(/event=H-GB20-20000/);
  await button(page,'15 秒').click();
  await expect(page.locator('.obs-members')).toContainText('P061 / P061.dp');
  await expect(page.locator('.obs-members')).toContainText('失效');
  await expect(targets).toContainText('未提供交付记录');
  await shot('invalidated');
  await button(page,'18 秒').click();
  await expect(page.locator('.obs-members')).toContainText('02:00:16');
  await expect(proof).toContainText('等待周期');
  await expect(proof).toContainText('02:00:20');
  await expect(targets).toContainText('未提供交付记录');
  await expect(button(page,'查询原回执')).toHaveCount(0);
  await shot('period');
  await button(page,'返回实时').click();
  await expect(targets).toContainText(linked?'回执 saved-A-1':'回执 receipt-A');
  await button(page,'查询原回执').click();
  await expect(targets).toContainText('仍待核实');
  await shot('unknown');
  await button(page,'查询原回执').click();
  await expect(targets).toContainText(linked?'已确认回执 saved-B-1':'已确认回执 receipt-B');
  await expect(targets).toContainText('回执待确认');
  const [first,second]=state.checks;
  expect(state.checks).toHaveLength(2);
  const key=state.result?.deliveries[1]??{outputId:'GB20-16',bindingVersion:'7',effectId:mode+'-effect-B',
    attemptId:mode+'-try-B',payloadDigest:expect.stringMatching(/^sha256:[0-9a-f]{64}$/)};
  expect(first).toEqual({spaceId,operationId:mode+'-H',runScope:mode+'-run-H',ownerEpoch:'7',version:'V5',
    groupId:'GB20',targetId:'B',outputId:key.outputId,bindingVersion:key.bindingVersion,effectId:key.effectId,
    attemptId:key.attemptId,payloadDigest:key.payloadDigest});
  expect(second).toEqual(first);
  state.confirmed=true;
  await button(page,'刷新观测').click();
  await expect(targets).toContainText('待结清 0 笔');
  await expect(button(page,'查询原回执')).toHaveCount(0);
  await shot('confirmed');
  await back();
  await expect(page.getByLabel('按交付目标筛选')).toHaveValue('B');
  await expect(rows(page)).toBeFocused();
  expect(state.writes).toEqual(['POST /api/control/spaces/plant-a/assets/bindings',
    'POST /api/workbench/spaces/plant-a/graphs/U/saves']);
  expect(state.errors).toEqual([]);
  const linkedEvidence=linked?{result:state.result,answers:state.answers,receipts:await state.bridge.finish()}:{};
  if (evidence) await writeFile(join(evidence,mode+'.json'),JSON.stringify({
    source:linked?'fixture-api+kafka+http':'fixture',stream:state.data.assets[0].points[0].binding.stream,
    writes:state.writes,checks:state.checks,...linkedEvidence
  },null,2)+'\n');
});

async function openPressurePoint(page,activity) {
  await page.setViewportSize({width:1440,height:1000});
  const state=await serve(page,'local');
  const spec={pointCode:'dp',templatePointId:'pump.dp',type:'FLOAT64',unit:'MPa',name:'压差'};
  state.data.templates=[{templateId:'pump',name:'循环泵',revision:'1',points:[spec]}];
  state.data.groups=[];
  state.data.assets=[{assetId:'P101',name:'循环泵 P101',templateId:'pump',revision:'1',
    points:[{...spec,businessPointId:'P101.dp',binding:null}]}];
  await page.route('**/instances/P101/points/P101.dp/dependencies',route=>{
    expect(route.request().method()).toBe('GET');
    return route.fulfill({json:activity()});
  });
  await connect(page,'assets&asset=P101');
  await button(page,'影响与订阅').click();
  const panel=page.getByRole('region',{name:'测点影响与订阅'});
  return {state,panel};
}

test('压差独立时序，读取 Kafka 接管后逐点核对的资产观测',async({page})=>{
  const file=new URL('../../../docs/point-subscriptions/subscription-view.json',import.meta.url);
  const activity=JSON.parse(await readFile(file,'utf8'));
  const {state,panel}=await openPressurePoint(page,()=>({...pointObservation(2),activity}));
  await expect(panel).toContainText('0.85 MPa');
  await expect(panel.locator('.reader')).toHaveText([
    /常驻.*有效 5 次/,/首次.*起点 4.*有效 1 次/,/恢复.*有效 5 次.*已追平.*补读 3 次/
  ]);
  await capture(page,'subscription-replay');
  expect(state.writes).toEqual([]);
  expect(state.errors).toEqual([]);
});

test('压差独立时序，缺口与超保留仅影响跨越缺失位置的订阅，补齐后原游标续读',async({page})=>{
  let index=0;
  const {state,panel}=await openPressurePoint(page,()=>pointObservation(index));
  const readers=panel.locator('.reader');
  await expect(readers).toHaveText([/常驻.*缺口暂停.*仅核对至 1/,/首次.*有效 1 次.*已追平/,/恢复.*缺口暂停.*仅核对至 1/]);
  await capture(page,'gap');
  index=1;
  await button(panel,'重查测点').click();
  await expect(readers).toHaveText([/常驻.*超出保留范围/,/首次.*有效 1 次.*已追平/,/恢复.*超出保留范围.*补读 0 次/]);
  await capture(page,'retention');
  index=2;
  await button(panel,'重查测点').click();
  await expect(panel).toContainText('0.85 MPa');
  await expect(readers).toHaveText([/常驻.*有效 5 次/,/首次.*起点 4.*有效 1 次/,/恢复.*有效 5 次.*已追平.*补读 3 次/]);
  await capture(page,'subscribed');
  expect(state.writes).toEqual([]);
  expect(state.errors).toEqual([]);
});
