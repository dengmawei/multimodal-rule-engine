// 只转交页面产生的工作台请求，目录、建图、保存和重开均经 AlarmDeliveryIT 中的控制器。
import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';

const lines=createInterface({input:process.stdin});
const incoming=lines[Symbol.asyncIterator]();
const next=async()=>JSON.parse((await incoming.next()).value);
const {catalog:items,scriptJson}=await next();
const vite=await createServer({logLevel:'silent',server:{host:'127.0.0.1',port:0,hmr:false}});
await vite.listen();
const origin='http://localhost:'+vite.httpServer.address().port;
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1440,height:900}});
const button=(name,where=page)=>where.getByRole('button',{name,exact:true});
const click=name=>button(name).click();
const panel=page.getByRole('region',{name:'场景建图与预检'});
const select=panel.getByLabel('告警事件目标');
const calls=[];
const last=suffix=>calls.filter(c=>c.path.endsWith(suffix)).at(-1);
const title=page.getByLabel('规则名称',{exact:true});
const saves=()=>calls.filter(c=>c.path.endsWith('/saves'));
let tail=Promise.resolve(),phase='connect',hold;
// 只保留阶段和固定状态，区分路由排队、控制器回执、浏览器收包与原修订读回。
const stages=[];
const observedPath=path=>/\/(saves|revisions\/[12])$/.exec(path)?.[1];
page.on('response',response=>{
  const step=observedPath(new URL(response.url()).pathname);
  if(step)stages.push(step+'-browser-'+response.status());
});
page.on('requestfailed',request=>{
  const step=observedPath(new URL(request.url()).pathname);
  if(step)stages.push(step+'-failed');
});
page.on('pageerror',error=>stages.push('page-'+error.name.replace(/[^A-Za-z]/g,'')));
async function routeApi(route){
  const req=route.request(),path=new URL(req.url()).pathname;
  const send=(json,status=200)=>route.fulfill({json,status});
  if(req.headers().authorization!=='Bearer '+'t'.repeat(40))return send({code:'UNAUTHENTICATED'},401);
  if(path.endsWith('/operator-access'))return send({actorId:'tester',spaceId:'plant',upload:false,manage:false,graphWrite:true});
  if(path.endsWith('/catalog'))return send({items,nextAfter:null});
  if(path.endsWith('/descriptor'))return send({...items.find(i=>path.includes(i.packageDigest)),
    packageFormatVersion:'1.1-candidate',compatibility:{frontendBridgeMajor:1},
    frontend:{mode:'iframe',entry:'frontend/index.html',requestedCapabilities:[]}});
  if(path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
  if(!path.startsWith('/api/workbench/spaces/plant/')||!/(graphs|scenario-|output-targets|trial-requests)/.test(path))
    return send({code:'FORBIDDEN'},403);
  const body=req.postDataJSON();
  const step=observedPath(path);
  if(step)stages.push(step+'-forward');
  process.stdout.write(JSON.stringify({path,body})+'\n');
  const {json,status}=await next();
  if(step)stages.push(step+'-mvc-'+status);
  calls.push({path,body,json,status});
  if(path.endsWith('/output-targets')&&hold)await hold.promise;
  await send(json,status);
  if(step)stages.push(step+'-fulfilled');
}

function check(body,rev){
  const graph=JSON.parse(body.graphJson),editor=JSON.parse(body.editorStateJson);
  assert.equal(graph.nodes.length,5);
  assert.equal(graph.edges.length,4);
  assert.deepEqual(graph.edges.find(e=>e.edgeId==='mapping.in'),{edgeId:'mapping.in',
    from:{nodeId:'sustained-alarm',portId:'out'},to:{nodeId:'mapping',portId:'in'}});
  assert.deepEqual(graph.terminals,[{nodeId:'count',portId:'out',mode:'DISCARD_AUDITED'}]);
  assert.deepEqual(editor.scenarioPlan.targets,rev?[{id:'alarms',bindingRevision:rev}]:[]);
  assert(!Object.hasOwn(editor,'publicationPanel'));
  if(!rev)return assert(!Object.hasOwn(graph,'alarmDelivery'));
  const fromServer=JSON.parse(last('/scenario-forms').json.edit.graphJson).alarmDelivery;
  assert.deepEqual(graph.alarmDelivery,fromServer);
  assert.deepEqual(Object.keys(fromServer).sort(),['bindingRevision','resourceDigest','targetId']);
  assert.equal(fromServer.targetId,'alarms');
  assert.equal(fromServer.bindingRevision,rev);
  assert.match(fromServer.resourceDigest,/^sha256:[a-f0-9]{64}$/);
}
async function choose(revision){
  await click('读取 HTTP 目标');
  await select.selectOption('alarms/'+revision);
}
async function save(n){
  const before=saves().length;
  phase='click-save-'+n;
  await click('保存草稿');
  phase='wait-revision-'+n;
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 '+n,{timeout:110000});
  phase='wait-precheck-'+n;
  await expect(panel).toContainText('PRECHECKED',{timeout:85000});
  phase='receipt-'+n;
  const saved=last('/saves');
  assert.equal(saves().length,before+1);
  assert.equal(saved.status,200);
  assert.equal(saved.body.expectedRevision,String(n-1));
  assert.equal(saved.json.resultRevision,String(n));
  assert.equal(saved.json.saveId,saved.body.saveId);
  assert.equal(saved.json.analysisState,'PARTIAL');
  assert.equal(saved.json.phase,'COMMITTED');
  phase='readback-'+n;
  const read=last('/revisions/'+n).json;
  assert.equal(read.graphJson,saved.body.graphJson);
  assert.equal(read.editorStateJson,saved.body.editorStateJson);
  check(read,n===1?null:'8');
  return saved.json.graphId;
}
async function trial(graph,rev){
  phase='plan-'+rev;
  const canvas=page.getByRole('region',{name:'告警与计数隔离核验'});
  await click('隔离试算视图');
  if(rev==='2')await expect(canvas).toContainText('仅收集隔离结果');
  await button('核验隔离计划',canvas).click();
  const file=canvas.getByLabel('离线样本与时钟脚本');
  await expect(file).toBeVisible({timeout:85000});
  const plan=last('/isolated-trial-plan').json.data.plan;
  assert.deepEqual(plan.graph,{spaceId:'plant',graphId:graph,graphRevision:rev});
  phase='sample-'+rev;
  await file.setInputFiles({name:'alarm.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify({plan,scriptJson}))});
  await expect(button('核对脚本',canvas)).toBeEnabled({timeout:85000});
  await button('核对脚本',canvas).click();
  await button('运行隔离试算',canvas).click();
  phase='trial-'+rev;
  await button('确认提交',canvas).click();
  await expect(canvas).toContainText('输出与预期一致',{timeout:110000});
  for(const text of ['触发 1','恢复 1','转换 2','去重对象 不可用（缺少对象标识）'])
    await expect(canvas.getByRole('table')).toContainText(text);
  const {body,json}=last('/isolated-trials');
  assert.equal(json.data.passed,true);
  assert.deepEqual(body.data,{request:{action:'TRIAL',base:plan.graph,requestId:body.data.request.requestId},
    plan,sampleVersion:'temperatures',clockScriptId:'interrupt',expectationId:'alarm-hour',outputMode:'ISOLATED'});
  assert.equal(last('/output').json.stale,false);
  assert.deepEqual(last('/output').json.output.actual,JSON.parse(scriptJson).expected);
  const dialog=canvas.getByRole('dialog',{name:'运行隔离试算'});
  await button('关闭',dialog).click();
  await expect(dialog).toBeHidden();
  return plan;
}
try{
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',route=>{
    const path=new URL(route.request().url()).pathname;
    // 空间复核在页面夹具内完成，不占用 Java 请求管道，不能让保存或预检阻塞定期复核。
    if(path.endsWith('/operator-access'))return routeApi(route);
    const step=observedPath(path);
    if(step)stages.push(step+'-queued');
    return tail=tail.then(()=>routeApi(route));
  });
  await page.goto(origin+'/?space=plant&view=graph');
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill('t'.repeat(40));
  await click('连接工作台');
  phase='audit';
  await page.getByLabel('新规则名称').fill('机组告警');
  await click('创建规则');
  await click('选择场景');
  await panel.getByLabel('业务场景').selectOption('ALARM');
  await panel.getByLabel('机组 ID').fill('U01');
  await expect(select).toHaveValue('audit');
  await click('生成并预检');
  await expect(panel).toContainText('PRECHECKED',{timeout:85000});
  const keys=['expectedRevision','packages','saveId','selection','template','title'];
  assert.deepEqual(Object.keys(last('/scenario-forms').body).sort(),keys);
  const graph=await save(1);
  const auditPlan=await trial(graph,'1');
  await click('换组或重建');
  for(const [code,status] of [['ALARM_TARGET_UNAPPROVED',403],['ALARM_TARGET_VERSION_CHANGED',409]]){
    phase=code;
    await choose('7');
    await click('替换画布并预检');
    await expect(page.locator('.error.graph-notice')).toContainText(code);
    assert.equal(last('/scenario-forms').status,status);
    await expect(select).toHaveValue('');
    await expect(button('替换画布并预检')).toBeDisabled();
  }
  phase='drift';
  await choose('7');
  await click('替换画布并预检');
  await expect(panel.getByText(/持续告警 →/)).toContainText('HTTP · alarms · R7',{timeout:85000});
  await expect(button('保存草稿')).toBeEnabled({timeout:85000});
  const selected=last('/scenario-forms').body;
  assert.deepEqual(Object.keys(selected).sort(),['alarmTarget',...keys]);
  assert.deepEqual(selected.alarmTarget,{id:'alarms',bindingRevision:'7'});
  await title.fill('待确认的告警规则');
  await expect(panel).toContainText('PRECHECKED',{timeout:85000});
  const before=saves().length;
  assert.equal(before,1);
  phase='drift-save';
  await click('保存草稿');
  const notice=page.locator('.error.graph-notice');
  await expect(notice).toContainText('GRAPH_CONFIGURATION_NOT_ADMITTED',{timeout:110000});
  await expect(notice).toContainText('sustained-alarm.out');
  await expect(notice).toContainText('/alarmDelivery');
  await expect(notice).toContainText('重选告警目标');
  const rejected=saves().slice(before);
  assert.equal(rejected.length,1);
  const [failed]=rejected;
  assert(failed.path.endsWith('/graphs/'+graph+'/saves'));
  assert.equal(failed.status,422);
  assert.equal(failed.json.code,'GRAPH_CONFIGURATION_NOT_ADMITTED');
  assert.equal(failed.body.expectedRevision,'1');
  assert.notEqual(failed.body.saveId,saves()[0].body.saveId);
  assert.equal(failed.body.title,'待确认的告警规则');
  check(failed.body,'7');
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  await expect(title).toHaveValue(failed.body.title);
  phase='retarget';
  await click('重选告警目标');
  await expect(select).toHaveValue('');
  await choose('8');
  await click('重新生成目标并预检');
  await expect(panel.getByText(/持续告警 →/)).toContainText('HTTP · alarms · R8',{timeout:85000});
  await expect(button('保存草稿')).toBeEnabled({timeout:85000});
  await expect(title).toHaveValue(failed.body.title);
  assert.equal(await save(2),graph);
  assert.notEqual(last('/saves').body.saveId,failed.body.saveId);
  assert.equal(last('/saves').body.title,failed.body.title);
  assert.deepEqual(JSON.parse(last('/saves').body.graphJson).nodes,JSON.parse(failed.body.graphJson).nodes);
  phase='reopen';
  await click('切换 / 新建');
  await page.getByLabel('规则 ID',{exact:true}).fill(graph);
  const opened=page.waitForResponse(r=>r.url().endsWith('/graphs/'+graph));
  await click('打开规则');
  await opened;
  await expect(panel).toContainText('PRECHECKED',{timeout:85000});
  check(last('/graphs/'+graph).json,'8');
  await click('结果输出视图');
  await expect(page.getByRole('region',{name:'场景发布目标'})).toHaveCount(0);
  const directed=await trial(graph,'2');
  assert.notEqual(auditPlan.planFingerprint,directed.planFingerprint);
  assert.equal(calls.filter(c=>c.path.endsWith('/isolated-trials')).length,2);
  assert(!calls.some(c=>/publish|dispatch|reservation|run-commands/.test(c.path)));
  phase='change-group';
  await click('换组或重建');
  await expect(select).toHaveValue('');
  hold=Promise.withResolvers();
  const response=page.waitForResponse(r=>r.url().endsWith('/output-targets'));
  await click('读取 HTTP 目标');
  await expect(button('读取中…',panel)).toBeVisible();
  for(const group of ['U02','U01'])await panel.getByLabel('机组 ID').fill(group);
  hold.resolve();
  await response;
  hold=null;
  await expect(select.locator('option[value="alarms/8"]')).toHaveCount(0);
  await choose('8');
  await panel.getByLabel('机组 ID').fill('U02');
  await expect(select).toHaveValue('');
  await expect(panel.getByLabel('temperature 点码')).toHaveValue('');
  await expect(button('替换画布并预检')).toBeDisabled();
}catch(error){
  const line=error.stack?.match(/alarm-delivery-local.mjs:\d+/g)?.join('/');
  const observed=calls.slice(-5).map(c=>c.path.split('/').at(-1).replace(/^[0-9a-f-]{36}$/,'id')+'-'+c.status);
  const saved=last('/saves');
  const {code,phase:state,reason,resultRevision,analysisState}=saved?.json??{};
  const receipt=[code,state,reason,resultRevision,analysisState].filter(v=>typeof v==='string'&&/^[A-Z_0-9]+$/.test(v));
  const ui=await page.locator('.error.graph-notice').allTextContents().catch(()=>[]);
  const rendered=ui.join(' ').match(/[A-Z_]{5,}/g)??[];
  const revision=await page.getByTestId('graph-revision').textContent({timeout:500}).catch(()=>'');
  const lookup=await button('查询原保存').isVisible().catch(()=>false);
  const disconnected=await page.getByLabel('测试访问凭据').isVisible().catch(()=>false);
  process.stdout.write(JSON.stringify({failure:[phase,line,error.name,'disconnected-'+disconnected,...receipt,...observed,...stages.slice(-9),
    ...rendered,'rev-'+revision?.match(/\d+/)?.[0],'lookup-'+lookup].join(' ')})+'\n');
  process.exitCode=1;
}finally{
  hold?.resolve();
  lines.close();
  process.stdin.pause();
  await browser.close();
  await vite.close();
}
