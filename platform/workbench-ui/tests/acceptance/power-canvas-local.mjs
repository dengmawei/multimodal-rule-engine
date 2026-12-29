// 由 PowerCanvasIT 启动。标准输入输出仅在测试进程内交换 MockMvc 请求和响应。
import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';

const lines=createInterface({input:process.stdin});
const incoming=lines[Symbol.asyncIterator]();
const next=async()=>JSON.parse((await incoming.next()).value);
const {catalog:items,scriptJson}=await next();
const spaceId='plant';
const vite=await createServer({logLevel:'silent',server:{host:'127.0.0.1',port:0,hmr:false}});
await vite.listen();
const origin='http://localhost:'+vite.httpServer.address().port;
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1440,height:900}});
page.setDefaultTimeout(30000);
const button=(name,where=page)=>where.getByRole('button',{name,exact:true});
const click=(name,where)=>button(name,where).click();
const calls=[];
let phase='login';
let tail=Promise.resolve();
let holdDirectory;
async function routeApi(route){
  const req=route.request(),path=new URL(req.url()).pathname;
  const send=(json,status=200)=>route.fulfill({json,status});
  if(req.headers().authorization!=='Bearer '+'t'.repeat(40))return send({code:'UNAUTHENTICATED'},401);
  if(path.endsWith('/operator-access'))return send({actorId:'tester',spaceId,upload:false,manage:false,graphWrite:true});
  if(path.endsWith('/catalog'))return send({items,nextAfter:null});
  if(path.endsWith('/descriptor'))return send({...items.find(i=>path.includes(i.packageDigest)),
    packageFormatVersion:'1.1-candidate',compatibility:{frontendBridgeMajor:1},
    frontend:{mode:'iframe',entry:'frontend/index.html',requestedCapabilities:[]}});
  if(path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
  if(!path.startsWith('/api/workbench/spaces/plant/')||
    !/\/(graphs|graph-save-requests|scenario-|output-targets|trial-requests)/.test(path))return send({code:'FORBIDDEN'},403);
  const body=req.postDataJSON();
  process.stdout.write(JSON.stringify({path,body})+'\n');
  const {json,status}=await next();
  calls.push({path,body,json,status});
  if(path.endsWith('/output-targets')&&holdDirectory)await holdDirectory.promise;
  if(path.endsWith('/saves')&&json.resultRevision==='2'&&json.phase==='COMMITTED')return route.abort();
  return send(json,status);
}
const matching=suffix=>calls.filter(r=>r.path.endsWith(suffix));
const last=suffix=>matching(suffix).at(-1);
const panel=page.getByRole('region',{name:'场景建图与预检'});
const status=state=>expect(panel).toContainText(state,{timeout:85000});
const terminal=panel.getByRole('combobox',{name:'功率终点',exact:true});
const revision=n=>expect(page.getByTestId('graph-revision')).toHaveText('修订 '+n,{timeout:110000});
const notice=page.locator('.error.graph-notice');
const canvas=page.getByRole('region',{name:'功率分钟积分隔离核验'});
async function trial(graph,rev){
  phase='plan-'+rev;
  await click('隔离试算视图');
  await click('核验隔离计划',canvas);
  const file=canvas.getByLabel('离线样本与时钟脚本');
  await expect(file).toBeVisible({timeout:85000});
  const plan=last('/isolated-trial-plan').json.data.plan;
  assert.deepEqual(plan.graph,{spaceId,graphId:graph,graphRevision:rev});
  phase='sample-'+rev;
  await file.setInputFiles({name:'minute.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify({plan,scriptJson}))});
  await expect(button('核对脚本',canvas)).toBeEnabled({timeout:85000});
  await click('核对脚本',canvas);
  await click('运行隔离试算',canvas);
  phase='trial-'+rev;
  await click('确认提交',canvas);
  await expect(canvas).toContainText('输出与预期一致',{timeout:110000});
  await expect(canvas.getByRole('table')).toContainText('P101');
  await expect(canvas.getByRole('table')).toContainText('确认量 1 kWh');
  await expect(canvas.getByRole('table')).toContainText('P102');
  await expect(canvas.getByRole('table')).toContainText('确认量 0.25 kWh');
  await expect(canvas.getByRole('table')).toContainText('完整量不可用');
  const {body,json}=last('/isolated-trials');
  assert.equal(json.data.passed,true);
  assert.deepEqual(body.data,{request:{action:'TRIAL',base:plan.graph,requestId:body.data.request.requestId},
    plan,sampleVersion:'two-pumps',clockScriptId:'minute',expectationId:'expiry',outputMode:'ISOLATED'});
  assert.equal(last('/output').json.stale,false);
  phase='close-report-'+rev;
  const dialog=canvas.getByRole('dialog',{name:'运行隔离试算'});
  await click('关闭',dialog);
  await expect(dialog).toBeHidden();
  phase='rebuild-'+rev;
}
async function duration(name,value){
  const input=panel.getByLabel(name);
  const checked=page.waitForResponse(r=>r.url().endsWith('/plan-preview'),{timeout:85000});
  await input.fill(value);
  await input.press('Tab');
  await checked;
  await expect(input).toHaveValue(value);
  await expect(input).toBeEnabled();
}
async function select(rev){
  await click('读取 HTTP 目标');
  await terminal.selectOption('energy/'+rev);
}
function verify(body,rev){
  const graph=JSON.parse(body.graphJson);
  assert.deepEqual(graph.edges,[{edgeId:'integral.in',from:{nodeId:'source',portId:'out'},to:{nodeId:'integral',portId:'in'}}]);
  const config=JSON.parse(graph.nodes.find(n=>n.nodeId==='integral').configJson);
  assert.deepEqual([config.periodMillis,config.offsetMillis,config.validForMillis],[60000,0,15000]);
  assert.deepEqual(JSON.parse(body.editorStateJson).scenarioPlan.targets,rev?[{id:'energy',bindingRevision:rev}]:[]);
  const generated=JSON.parse(last('/scenario-forms').json.edit.graphJson);
  assert.deepEqual(graph.terminals,generated.terminals);
  assert.equal(graph.terminals.length,1);
  assert.equal(graph.terminals[0].mode,rev?'HTTP_RECEIPT':'DISCARD_AUDITED');
  if(rev)assert.match(graph.terminals[0].resourceDigest,/^sha256:[a-f0-9]{64}$/);
}

try{
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',route=>tail=tail.then(()=>routeApi(route)));
  await page.goto(origin+'/?space=plant&view=graph');
  await page.getByLabel('空间 ID').fill(spaceId);
  await page.getByLabel('测试访问凭据').fill('t'.repeat(40));
  await click('连接工作台');
  phase='blank';
  await page.getByLabel('新规则名称').fill('机组积分');
  await click('创建规则');
  await click('选择场景');
  await panel.getByLabel('业务场景').selectOption('POWER');
  await panel.getByLabel('机组 ID').fill('U01');
  await expect(terminal).toHaveValue('audit');
  await click('生成并预检');
  phase='defaults';
  await status('BLOCKED');
  const keys=['expectedRevision','packages','saveId','selection','template','title'];
  assert.deepEqual(Object.keys(last('/scenario-forms').body).sort(),keys);
  assert(last('/plan-preview').json.analysis.diagnostics.some(d=>d.code==='POWER_MINUTE_REQUIRED'));
  await expect(panel.getByLabel('积分周期')).toHaveValue('1800000');
  await expect(panel.getByLabel('功率时效')).toHaveValue('900000');
  phase='minute';
  await duration('积分周期','60000');
  await duration('积分偏移','1000');
  await duration('功率时效','15000');
  await status('BLOCKED');
  await duration('积分偏移','0');
  await status('PRECHECKED');
  phase='audit';
  await click('保存草稿');
  await revision(1);
  await status('PRECHECKED');
  assert.equal(last('/saves').json.analysisState,'PARTIAL');
  verify(last('/saves').body,null);
  const graph=last('/saves').json.graphId;
  await trial(graph,'1');
  await click('换组或重建');
  for(const [code,http] of [['POWER_TARGET_UNAPPROVED',403],['POWER_TARGET_VERSION_CHANGED',409]]){
    phase=code;
    await select('7');
    await click('替换画布并预检');
    await expect(notice).toContainText(code);
    await expect(notice).toContainText('integral /targets');
    assert.equal(last('/scenario-forms').status,http);
    await expect(terminal).toHaveValue('');
    await expect(button('替换画布并预检')).toBeDisabled();
    await expect(panel).toContainText('仅审计，不外发');
    await revision(1);
  }
  phase='regenerate';
  await select('7');
  await click('替换画布并预检');
  await expect(panel.getByText(/工作台来源 →/)).toContainText('HTTP · energy · R7');
  await status('PRECHECKED');
  await expect(canvas.getByRole('table')).toHaveCount(0);
  await expect(button('核验隔离计划',canvas)).toBeDisabled();
  const request=last('/scenario-forms').body;
  assert.deepEqual(Object.keys(request).sort(),[...keys,'powerTarget'].sort());
  assert.deepEqual(request.powerTarget,{id:'energy',bindingRevision:'7'});
  assert.deepEqual(request.template,{graphId:graph,revision:'1'});
  await expect(panel.getByLabel('积分周期')).toHaveValue('60000');
  phase='drift';
  await page.getByLabel('规则名称',{exact:true}).fill('未保存的分钟积分');
  await status('PRECHECKED');
  await click('保存草稿');
  await expect(notice).toContainText('可直接重选功率终点',{timeout:110000});
  assert.equal(last('/saves').status,422);
  assert.equal(last('/saves').json.code,'GRAPH_CONFIGURATION_NOT_ADMITTED');
  verify(last('/saves').body,'7');
  await revision(1);
  phase='rebind';
  await click('重选功率终点');
  await select('8');
  await click('重新生成终点并预检');
  await expect(panel.getByText(/工作台来源 →/)).toContainText('HTTP · energy · R8');
  await status('PRECHECKED');
  await expect(page.getByLabel('规则名称',{exact:true})).toHaveValue('未保存的分钟积分');
  await expect(panel.getByLabel('功率时效')).toHaveValue('15000');
  phase='lost-receipt';
  await click('保存草稿');
  await expect(button('查询原保存')).toBeEnabled({timeout:110000});
  const committed=last('/saves');
  assert.equal(committed.json.phase,'COMMITTED');
  assert.equal(committed.json.analysisState,'PARTIAL');
  verify(committed.body,'8');
  await click('查询原保存');
  await revision(2);
  await status('PRECHECKED');
  assert.equal(matching('/saves').length,3);
  assert.equal(last('/graph-save-requests/'+committed.body.saveId).json.resultRevision,'2');
  const readback=last('/revisions/2').json;
  assert.equal(readback.graphId,graph);
  assert.equal(readback.revision,'2');
  assert.equal(readback.graphJson,committed.body.graphJson);
  assert.equal(readback.editorStateJson,committed.body.editorStateJson);
  phase='reopen';
  await click('切换 / 新建');
  await page.getByLabel('规则 ID',{exact:true}).fill(graph);
  const opened=page.waitForResponse(r=>r.url().endsWith('/graphs/'+graph));
  await click('打开规则');
  await opened;
  await status('PRECHECKED');
  await expect(panel).toContainText('HTTP · energy · R8');
  assert.equal(last('/graphs/'+graph).json.revision,'2');
  await trial(graph,'2');
  await click('换组或重建');
  await expect(terminal).toHaveValue('');
  await expect(button('替换画布并预检')).toBeDisabled();
  phase='old-directory';
  // 同组改回也不能复活先前请求。仅延后原响应，不构造目录或终点。
  holdDirectory=Promise.withResolvers();
  const read=page.waitForResponse(r=>r.url().endsWith('/output-targets'));
  await click('读取 HTTP 目标');
  await expect(button('读取中…',panel)).toBeVisible();
  await panel.getByLabel('机组 ID').fill('U02');
  await panel.getByLabel('机组 ID').fill('U01');
  holdDirectory.resolve();
  await read;
  holdDirectory=null;
  await expect(terminal).toHaveValue('');
  await expect(terminal.locator('option[value="energy/8"]')).toHaveCount(0);
  await select('8');
  for(const group of ['U02','U01']){
    await panel.getByLabel('机组 ID').fill(group);
    await expect(terminal).toHaveValue('');
    await expect(terminal.locator('option[value="energy/8"]')).toHaveCount(0);
    await expect(panel.getByLabel('power 点码')).toHaveValue('');
    await expect(button('替换画布并预检')).toBeDisabled();
  }
  assert.equal(matching('/saves').length,3);
  await click('收起场景表单');
  phase='invalidate';
  await duration('积分偏移','1000');
  await status('BLOCKED');
  await expect(page.getByText('输出与预期一致')).toHaveCount(0);
  await expect(button('核验隔离计划')).toBeDisabled();
  assert.equal(matching('/isolated-trials').length,2);
}catch(error){
  const lastCall=calls.at(-1);
  const codes=lastCall?.json.analysis?.diagnostics?.map(d=>d.code)??[];
  const line=error.stack?.match(/power-canvas-local.mjs:\d+/g)?.at(-1);
  const observed=calls.slice(-5).map(c=>c.path.split('/').at(-1).replace(/^[0-9a-f-]{36}$/,'id')+'-'+c.status);
  const visible=(await notice.textContent({timeout:500}).catch(()=>''))?.match(/[A-Z_]{5,}/)?.[0];
  process.stdout.write(JSON.stringify({failure:[phase,lastCall?.status,lastCall?.json.code,...codes,visible,line,...observed].join(' ')})+'\n');
  process.exitCode=1;
}finally{
  lines.close();
  process.stdin.pause();
  await browser.close();
  await vite.close();
}
