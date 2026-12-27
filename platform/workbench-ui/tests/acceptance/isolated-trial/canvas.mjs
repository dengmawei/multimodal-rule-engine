import {chromium,expect} from '@playwright/test';
import {mkdir,readFile,writeFile} from 'node:fs/promises';
import {createServer} from 'node:net';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {resolve} from 'node:path';
import {createInterface} from 'node:readline';
import {setTimeout as pause} from 'node:timers/promises';

const [name,root,upstream]=process.argv.slice(2);
const token=process.env.TRIAL_BEARER;
delete process.env.TRIAL_BEARER;
const strict=name==='strict',attached=name!=='missing';
const panels=process.env.TRIAL_PANELS==='true'&&attached;
const bound=panels&&strict;
const checks={};
const sample=JSON.parse(await readFile(resolve(root,'sample.json'),'utf8'));
const channel=createInterface({input:process.stdin});
const command=async value=>{
  const reply=once(channel,'line');
  process.stdout.write(value+'\n');
  expect((await reply)[0]).toBe('ok');
};
const catalog=Object.entries(sample.packages).map(([operatorType,pin],i)=>({
  ...pin,operatorType,operationId:'op'+i,packageId:operatorType,packageVersion:'1.0.0',state:'AVAILABLE'
}));
const socket=createServer().listen(0,'127.0.0.1');
await once(socket,'listening');
const port=socket.address().port;
socket.close();
await once(socket,'close');
const origin='http://127.0.0.1:'+port;
const w='/api/workbench/spaces/plant',t='/api/t05/spaces/plant';
const fixed=(path,value)=>"location = "+path+" { default_type application/json; return 200 '"+JSON.stringify(value)+"'; }";
const prefix=root.replaceAll('\\','/')+'/';
await mkdir(root+'/logs');
await mkdir(root+'/temp');
// 仅提供登录目录、算子摘要和空列表。图、场景、回读和全部试算路由都代理至工作台控制器。
await writeFile(root+'/nginx.conf',`
daemon off;
master_process off;
events { worker_connections 128; }
http {
  types { text/html html; application/javascript js; text/css css; }
  server {
    listen 127.0.0.1:${port};
    root "${resolve('dist').replaceAll('\\','/')}";
    ${fixed('/workbench-runtime.json',{pluginOrigin:'http://localhost:'+port})}
    ${fixed(t+'/operator-access',{spaceId:'plant',actorId:'tester',graphWrite:true,manage:false,upload:false})}
    ${fixed(t+'/catalog',{items:catalog,nextAfter:null})}
    ${catalog.map(item=>fixed(t+'/catalog/'+item.packageDigest+'/descriptor',{...item,packageFormatVersion:'1.1-candidate',
      compatibility:{frontendBridgeMajor:1},frontend:{mode:'iframe',entry:'frontend/index.html',requestedCapabilities:[]}})).join('\n')}
    ${fixed(w+'/graph-directory',{items:[],nextAfter:null})}
    location /api/workbench/ { proxy_read_timeout 120s; proxy_pass http://127.0.0.1:${upstream}; }
  }
}`);
const server=spawn(process.env.TRIAL_NGINX,['-p',prefix,'-c','nginx.conf'],{cwd:root,windowsHide:true,stdio:['ignore','ignore','inherit']});
const calls=[],errors=[],runs=[];
let browser,page;
const button=label=>page.getByRole('button',{name:label,exact:true});
const section=()=>page.getByRole('region',{name:'场景建图与预检'});
const panel=()=>page.getByRole('region',{name:'同窗隔离核验'});
const wait=path=>page.waitForResponse(r=>r.url().endsWith(path));
const auth={headers:{Authorization:'Bearer '+token}};
async function connect(query=''){
  page=await browser.newPage({viewport:{width:1440,height:1000}});
  page.setDefaultTimeout(120000);
  page.on('pageerror',e=>errors.push(e.message));
  page.on('response',r=>{
    const path=new URL(r.url()).pathname;
    if(path.startsWith(w)){
      calls.push({path,method:r.request().method(),status:r.status()});
      console.error(r.status(),path);
    }
  });
  await page.goto(origin+'/?space=plant&view=graph'+query);
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill(token);
  await button('连接工作台').click();
}
async function checkPlan(status){
  await button('隔离试算视图').click();
  const result=wait('/isolated-trial-plan');
  await button('核验隔离计划').click();
  const res=await result;
  expect(res.status()).toBe(status);
  return res.json();
}
// 由窗口插槽实际提交参数差量。随后才申请完整策略，避免把本地口径演示当成试算。
async function editWindow(){
  await page.locator('[data-node-id="equal"] .graph-node-handle').click();
  await button('配置窗口与同窗关联').click();
  const dialog=page.getByRole('dialog',{name:'窗口统计与关联参数'});
  const coverage=dialog.getByLabel('每泵最低覆盖');
  await expect(coverage).toHaveValue('100');
  await coverage.fill('75');
  await dialog.screenshot({path:resolve(root,'window.png')});
  const preview=wait('/plan-preview');
  await button('应用窗口参数').click();
  const result=await (await preview).json();
  expect(result.scenario.status).toBe('PRECHECKED');
  expect(result.analysis.status).toBe('PARTIAL');
  expect(result.scenario.editSequence).toBe(2);
  await expect(section()).toContainText('编辑 2');
  await expect(section()).toContainText('预检通过');
  checks.windowEdit=result.scenario.editSequence;
}

const targets=[{id:'window-mean',bindingRevision:'3'}];
async function outputs(edit=false){
  const directory=wait('/output-targets');
  await button('结果输出视图').click();
  expect((await directory).status()).toBe(200);
  const view=page.getByRole('region',{name:'场景发布目标'});
  await expect(panel()).toBeHidden();
  await expect(view).toBeVisible();
  if(edit){
    await view.getByLabel('来源端口').selectOption('equal/out');
    await view.getByLabel('可选目标').selectOption('window-mean');
    await button('添加目标').click();
    await expect(view.getByLabel('mean · DECIMAL:42:18 ℃')).toHaveValue('mean');
    const preview=wait('/plan-preview');
    const refreshed=wait('/output-targets');
    await button('应用目标并预检').click();
    expect((await refreshed).status()).toBe(200);
    const result=await (await preview).json();
    expect(result.scenario.status).toBe('PRECHECKED');
    expect(result.scenario.targets).toEqual(targets);
    expect(result.analysis.status).toBe('PARTIAL');
    await expect(section()).toContainText('预检通过');
  }
  await expect(view).toContainText(bound?'已应用 1 项':'已应用 0 项');
  if(bound){
    await expect(view.getByLabel('来源端口')).toHaveValue('equal/out');
    await expect(view.getByLabel('mean · DECIMAL:42:18 ℃')).toHaveValue('mean');
  }
  if(!edit)await view.screenshot({path:resolve(root,'output.png')});
}

async function replay(){
  const plan=await checkPlan(200);
  expect(plan.data.plan.graph.graphRevision).toBe('1');
  const recheck=wait('/isolated-trial-plan');
  await panel().getByLabel('离线样本与时钟脚本').setInputFiles(resolve(root,'script.json'));
  expect((await recheck).status()).toBe(200);
  await expect(panel()).toContainText('P101.temperature');
  await panel().getByRole('button',{name:/P101\.temperature/}).click();
  await expect(page.locator('[data-node-id="window"] [data-port-id="in"]')).toBeFocused();
  await button('核对脚本').click();
  await button('运行隔离试算').click();
  const submitted=wait('/isolated-trials'),output=wait('/output');
  await button('确认提交').click();
  const res=await output;
  expect(res.status()).toBe(200);
  const detail=await res.json();
  const {report,output:{records,...data}}=detail;
  const sent=(await submitted).request().postDataJSON();
  expect(sent).toEqual({formatVersion:2,kind:'trial',data:report.trial});
  expect(Object.keys(sent.data).sort()).toEqual(['clockScriptId','expectationId','outputMode','plan','request','sampleVersion']);
  expect(report.trial.plan).toEqual(plan.data.plan);
  expect(report.trial.outputMode).toBe('ISOLATED');
  expect(report.passed).toBe(true);
  expect(data.actual).toEqual([{atMillis:10000,value:strict?'28':'26'}]);
  expect(data.trace.some(v=>v.kind==='RESTART')).toBe(true);
  expect(data.trace.filter(v=>v.decision==='LATE')).toHaveLength(strict?0:1);
  await button('关闭').click();
  await expect(panel()).toContainText('输出与预期一致');
  if(panels){
    await outputs();
    await button('隔离试算视图').click();
    await expect(panel()).toContainText(report.reportId);
    await expect(panel()).toContainText('输出与预期一致');
    checks.outputRoundTrips=(checks.outputRoundTrips??0)+1;
  }
  await button('编排画布视图').click();
  await button('隔离试算视图').click();
  const id=report.trial.request.requestId;
  const original=wait('/trial-requests/'+id),again=wait('/trial-requests/'+id+'/output');
  await button('查证原报告').click();
  expect((await (await original).json()).data).toEqual(report);
  expect(await (await again).json()).toEqual(detail);
  await expect(panel().getByRole('table')).toContainText(strict?'28 ℃':'26 ℃');
  await expect(button('运行此修订')).toHaveCount(0);
  await expect(button('调试规则')).toHaveCount(0);
  runs.push({...detail,output:{...data,recordCount:records.length}});
}
try{
  for(let i=0;i<50&&server.exitCode===null;i++){
    try{if((await fetch(origin)).ok)break;}catch{}
    await pause(100);
  }
  expect(server.exitCode).toBeNull();
  browser=await chromium.launch({channel:'chrome',headless:true});
  await connect();
  await page.getByLabel('新规则名称').fill('同窗试算');
  const create=wait('/graphs');
  await button('创建规则').click();
  const created=await (await create).json();
  expect(created.resultRevision).toBe('0');
  const g=w+'/graphs/'+created.graphId;
  await button('选择场景').click();
  await section().getByRole('combobox',{name:'业务场景'}).selectOption('WINDOW');
  await page.getByLabel('机组 ID',{exact:true}).fill(sample.selection.groupId);
  await button('生成并预检').click();
  await expect(section()).toContainText('预检通过',{timeout:85000});
  if(panels)await editWindow();
  if(strict){
    await button('核对可信进度并应用完整策略').click();
    await expect(section()).toContainText('EVENT_TIME',{timeout:85000});
    await expect(section()).toContainText('预检通过',{timeout:85000});
  }
  if(bound)await outputs(true);
  await button('隔离试算视图').click();
  await expect(button('核验隔离计划')).toBeDisabled();
  const save=wait('/saves'),readback=wait('/revisions/1');
  await button('保存草稿').click();
  const saved=await save;
  const receipt=await saved.json();
  expect(receipt.phase).toBe('COMMITTED');
  expect(receipt.resultRevision).toBe('1');
  const submitted=saved.request().postDataJSON();
  const graph=await (await readback).json();
  for(const field of ['graphJson','editorStateJson'])expect(JSON.parse(graph[field])).toEqual(JSON.parse(submitted[field]));
  expect(graph.analysis.status).toBe('PARTIAL');
  expect(graph.analysis.plan).toBeNull();
  expect(graph.analysis).not.toHaveProperty('scenarioTrialFingerprint');
  if(panels){
    const {scenarioPlan,publicationPanel}=JSON.parse(graph.editorStateJson);
    expect(scenarioPlan.targets).toEqual(bound?targets:[]);
    expect(scenarioPlan.editSequence).toBe(bound?4:2);
    const nodes=JSON.parse(graph.graphJson).nodes;
    for(const nodeId of ['window','equal']){
      const config=JSON.parse(nodes.find(row=>row.nodeId===nodeId).configJson);
      expect(config.coveragePercent).toBe(75);
      expect(config.policy).toBe(strict?'STRICT':'TIMELY');
    }
    if(bound){
      expect(publicationPanel.nodeId).toBe('equal');
      expect(publicationPanel.selections[0].fields).toEqual({mean:'mean'});
    }
    Object.assign(checks,{savedEdit:scenarioPlan.editSequence,targets:scenarioPlan.targets,publicationPanel});
  }
  await expect(section()).toContainText('修订 1');
  await expect(section()).toContainText('预检通过',{timeout:85000});
  await expect(button('运行此修订')).toHaveCount(0);
  await expect(button('调试规则')).toHaveCount(0);
  const stale=await page.request.get(origin+g+'/revisions/0/isolated-trial-plan',auth);
  expect(stale.status()).toBe(409);
  expect((await stale.json()).code).toBe('GRAPH_REVISION_CONFLICT');
  await command(created.graphId);
  if(!attached){
    expect((await checkPlan(409)).code).toBe('GRAPH_PLAN_NOT_VALID');
    await expect(panel()).toContainText('409 · GRAPH_PLAN_NOT_VALID');
    await panel().getByRole('button',{name:/定位 window/}).click();
    await expect(page.locator('[data-node-id="window"] [data-port-id="in"]')).toBeFocused();
    await expect(button('核对脚本')).toHaveCount(0);
  }else{
    if(panels){
      const rejected=await checkPlan(403);
      expect(rejected.data.code).toBe('ACCESS_DENIED');
      await expect(panel()).toContainText('权限已撤回');
      await expect(button('核对脚本')).toHaveCount(0);
      checks.denied=rejected.data.code;
      await command('grant');
    }
    await replay();
    await panel().screenshot({path:resolve(root,'panel.png')});
    const edited=wait('/plan-preview');
    await page.getByLabel('规则名称',{exact:true}).fill('修改后的同窗');
    await expect(panel()).toContainText('旧报告失效');
    await expect(button('核验隔离计划')).toBeDisabled();
    await expect(panel().getByRole('table')).toHaveCount(0);
    // 图操作串行访问内存行，先排空原页的自动预检，再用独立上下文回读保存稿。
    expect((await edited).status()).toBe(200);
    await page.close();
    await connect('&graph='+created.graphId+'&revision=1');
    await expect(section()).toContainText('预检通过',{timeout:85000});
    await replay();
    expect(runs[0].report.trial.plan).toEqual(runs[1].report.trial.plan);
    expect(runs[0].output.namespace).not.toBe(runs[1].output.namespace);
    expect(runs[0].report.reportId).not.toBe(runs[1].report.reportId);
    if(bound){
      // 已保存引用仍为 R3。仅在受控目录切至 R4，旧引用不能再获准。
      await command('rotate');
      const conflict=await page.request.get(origin+g+'/revisions/1/isolated-trial-plan',auth);
      expect(conflict.status()).toBe(409);
      checks.rotated=(await conflict.json()).code;
      expect(checks.rotated).toBe('SCENARIO_TRIAL_PLAN_CHANGED');
    }
    await command('revoke');
    const denied=wait('/trial-requests/'+runs[1].report.trial.request.requestId);
    await button('查证原报告').click();
    expect((await denied).status()).toBe(403);
    await expect(panel()).toContainText('权限已撤回');
    await expect(panel().getByRole('table')).toHaveCount(0);
    const refusal=await checkPlan(403);
    expect(refusal.kind).toBe('error');
    expect(refusal.data.code).toBe('ACCESS_DENIED');
  }
  expect(calls.filter(c=>c.path.endsWith('/isolated-trials'))).toHaveLength(attached?2:0);
  expect(calls.filter(c=>c.method!=='GET'&&![w+'/graphs',g+'/scenario-forms',g+'/plan-preview',g+'/saves',
    g+'/isolated-trials'].includes(c.path))).toEqual([]);
  expect(errors).toEqual([]);
  await writeFile(resolve(root,'result.json'),JSON.stringify({name,chrome:browser.version(),created,receipt,checks,
    graph:JSON.parse(graph.graphJson),status:graph.analysis.status,readbackMatched:true,oldRevision:stale.status(),
    located:'window.in',localChangeInvalidated:attached,revocationChecked:attached,calls,runs},null,2)+'\n');
}catch(error){
  console.error(errors,(await page?.locator('body').innerText())?.slice(0,2000));
  throw error;
}finally{
  channel.close();
  await browser?.close();
  if(server.exitCode===null)server.kill();
}
