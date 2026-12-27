import {chromium,expect} from '@playwright/test';
import {editEnergy,verifyEnergy} from './energy-scenario.mjs';
import {mkdir,readFile,writeFile} from 'node:fs/promises';
import {existsSync} from 'node:fs';
import {createServer} from 'node:net';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {resolve} from 'node:path';
import {setTimeout as pause} from 'node:timers/promises';

const [root,upstream,nginx,windowMetric]=process.argv.slice(2);
const sample=JSON.parse(await readFile(resolve(root,'request.json'),'utf8'));
const targets=existsSync(resolve(root,'targets'))?await import('./scenario-targets-proxy.mjs'):null;
const {kind,groupId,scopeId,scopeVersion,snapshotDigest}=sample.selection;
const alarmEvidence=kind==='ALARM' && process.env.ALARM_PROXY_EVIDENCE;
const catalog=Object.entries(sample.packages).map(([operatorType,pin],i)=>({
  ...pin,operatorType,operationId:'op'+i,packageId:operatorType,packageVersion:'1.0.0',state:'AVAILABLE'
}));
const socket=createServer().listen(0,'127.0.0.1');
await once(socket,'listening');
const port=socket.address().port;
socket.close();
await once(socket,'close');
const origin='http://127.0.0.1:'+port;
const w='/api/workbench/spaces/plant',g=w+'/graphs/graph',t='/api/t05/spaces/plant';
const fixed=(path,value)=>"location = "+path+" { default_type application/json; return 200 '"+JSON.stringify(value)+"'; }";
const prefix=root.replaceAll('\\','/')+'/';
await mkdir(root+'/logs',{recursive:true});
await mkdir(root+'/temp',{recursive:true});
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
    ${fixed(t+'/operator-access',{spaceId:'plant',actorId:'alice',graphWrite:true,manage:false,upload:false})}
    ${fixed(t+'/catalog',{items:catalog,nextAfter:null})}
    ${catalog.map(item=>fixed(t+'/catalog/'+item.packageDigest+'/descriptor',{...item,packageFormatVersion:'1.1-candidate',
      compatibility:{frontendBridgeMajor:1},frontend:{mode:'iframe',entry:'frontend/index.html',requestedCapabilities:[]}})).join('\n')}
    ${fixed(w+'/graph-directory',{items:[],nextAfter:null})}
    location /api/workbench/ { proxy_pass http://127.0.0.1:${upstream}; }
  }
}`);
const server=spawn(nginx,['-p',prefix,'-c','nginx.conf'],{cwd:root,windowsHide:true,stdio:'inherit'});
let browser;
try{
  for(let i=0;i<50&&server.exitCode===null;i++){
    try{if((await fetch(origin)).ok)break;}catch{}
    await pause(100);
  }
  expect(server.exitCode).toBeNull();
  browser=await chromium.launch({channel:'chrome',headless:true});
  const page=await browser.newPage({viewport:{width:1440,height:1000}});
  const button=name=>page.getByRole('button',{name,exact:true});
  const section=page.getByRole('region',{name:'场景建图与预检'});
  const success=()=>expect(section).toContainText('预检通过',{timeout:15000});
  page.on('pageerror',e=>console.error(e.message));
  page.on('response',r=>{
    if(r.url().includes('/api/workbench/'))console.log(kind,r.status(),new URL(r.url()).pathname);

  });
  async function exercise(){
    page.setDefaultTimeout(10000);
    await page.goto(origin+'/?space=plant&view=graph&graph=graph&revision=1');
    await page.getByLabel('空间 ID').fill('plant');
    await page.getByLabel('测试访问凭据').fill('x'.repeat(32));
    await button('连接工作台').click();
    await button('选择场景').click({timeout:10000});
    await section.getByRole('combobox',{name:'业务场景'}).selectOption(kind,{timeout:5000});
    await page.getByLabel('机组 ID',{exact:true}).fill(groupId);
    if(scopeId){
      await page.getByLabel('表计范围').fill(scopeId);
      await page.getByLabel('范围版本').fill(scopeVersion);
    }
    if(snapshotDigest)await page.getByLabel('授权快照摘要').fill(snapshotDigest);
    const projected=page.waitForResponse(r=>r.url()===origin+g+'/plan-preview',{timeout:20000});
    await button('生成并预检').click({timeout:10000});
    await success();
    const preview=await (await projected).json();
    expect(preview.scenario.status).toBe('PRECHECKED');
    expect(preview.analysis.plan).toBeNull();
    expect(preview.scenario.points.every(p=>p.fieldPath&&p.unit)).toBe(true);
    expect(preview.analysis.nodes.every(n=>n.ports.some(p=>p.direction==='OUTPUT'&&p.fields?.length))).toBe(true);
    await expect(section).toContainText('PARTIAL');
    await expect(section).toContainText('不可试算或运行');
    await expect(button('运行此修订')).toHaveCount(0);
    await expect(button('调试规则')).toHaveCount(0);
    if(kind==='ALARM'){
      expect(preview.analysis.diagnostics).toContainEqual(expect.objectContaining({
        code:'SCENARIO_TRIAL_CHAIN_UNSUPPORTED',nodeId:'mapping',portId:'in',severity:'WARNING'}));
      await expect(section).toContainText('不支持完整告警计数链');
      if(alarmEvidence){
        const {editAlarm}=await import('./alarm-proxy.mjs');
        await editAlarm(page,section,origin+g,sample,alarmEvidence);
      }
    }
    if(kind==='WINDOW'){
      expect(preview.analysis.diagnostics).toContainEqual(expect.objectContaining({
        code:'SCENARIO_TRIAL_SOURCE_REQUIRED',nodeId:'window',portId:'in',fieldPath:'/nodes/source',severity:'WARNING'}));
      await expect(section).toContainText('尚缺受信来源包');
      await page.locator('[data-node-id="equal"] .graph-node-handle').click();
      const fields=page.locator('.graph-detail .field-list');
      const output=preview.analysis.nodes.find(n=>n.nodeId==='window').ports.find(p=>p.direction==='OUTPUT');
      await expect(fields.first()).toContainText(output.fields[0].path);
      if(windowMetric){
        const {verifyWindow}=await import('./window-scenario-proxy.mjs');
        await verifyWindow({page,origin,g,section,success,button,metric:windowMetric});
        return;
      }
      await button('核对可信进度并应用完整策略').click();
      await expect(section).toContainText('编辑 2',{timeout:15000});
      await success();
      await expect(section).toContainText('EVENT_TIME');
    }
    const control={PRESSURE:'inlet 时效',REALTIME:'成员时效',METER:'班次等待',POWER:'功率时效'}[kind];
    if(control){
      const duration=page.getByLabel(control);
      await duration.fill('12000');
      await duration.press('Tab');
      await expect(section).toContainText('编辑 2');
      await success();
      await expect(duration).toHaveValue('12000');
    }
    const output=['METER','POWER'].includes(kind)&&process.env.ENERGY_REVIEW_REPORT;
    const binding=output&&await editEnergy({page,kind,section,success,button,preview,output});
    if(targets)await targets.edit(page,root,origin+g);
    const committed=page.waitForResponse(r=>r.url()===origin+g+'/saves',{timeout:20000});
    await button('保存草稿').click();
    const response=await committed;
    expect(response.status()).toBe(200);
    const submitted=response.request().postDataJSON();
    expect((await response.json()).resultRevision).toBe('2');
    await expect(section).toContainText('修订 2');
    await success();
    const auth={headers:{Authorization:'Bearer '+'x'.repeat(32)}};
    const saved=await (await page.request.get(origin+g+'/revisions/2',auth)).json();
    expect(JSON.parse(saved.graphJson)).toEqual(JSON.parse(submitted.graphJson));
    expect(JSON.parse(saved.editorStateJson)).toEqual(JSON.parse(submitted.editorStateJson));
    expect(saved.analysis.status).toBe('PARTIAL');
    const scope=JSON.parse(saved.editorStateJson).scenarioPlan;
    expect(scope.selection).toEqual(sample.selection);
    const expectedSequence=targets?4:alarmEvidence?5:output?(kind==='METER'?6:3):kind==='ALARM'?1:2;
    expect(scope.editSequence).toBe(expectedSequence);
    const graph=JSON.parse(saved.graphJson);
    const params=Object.fromEntries(graph.nodes.map(n=>[n.nodeId,JSON.parse(n.configJson)]));
    expect(saved.analysis).not.toHaveProperty('scenarioTrialFingerprint');
    if(kind==='WINDOW'){
      expect(Object.keys(params).sort()).toEqual(['equal','window']);
      expect([params.window.policy,params.equal.policy]).toEqual(['STRICT','STRICT']);
      expect(graph.terminals).toEqual([]);
    }
    if(output)await verifyEnergy({page,kind,url:origin+g,params,graph,scope,saved,submitted,output,binding});
    else if(kind==='METER')expect([params.shift.delayMillis,params.day.delayMillis]).toEqual([12000,0]);
    if(kind==='PRESSURE')expect(params.join.roles.map(r=>r.ageMs)).toEqual([12000,15000]);
    if(kind==='ALARM')expect(Object.keys(params).sort()).toEqual(['condition','count','mapping','sustained-alarm']);
    const stale=await page.request.post(origin+g+'/plan-preview',{...auth,data:submitted});
    expect(stale.status()).toBe(409);
    expect((await stale.json()).code).toBe('GRAPH_REVISION_CONFLICT');
    const trial=await page.request.get(origin+g+'/revisions/2/isolated-trial-plan',auth);
    expect(trial.status()).toBe(409);
    expect((await trial.json()).code).toBe('GRAPH_PLAN_NOT_VALID');
    if(alarmEvidence){
      const {checkAlarm}=await import('./alarm-proxy.mjs');
      await checkAlarm(page,params,graph,saved,alarmEvidence,browser.version());
    }
    if(targets)await targets.readback(page,root,origin+g,auth,saved,submitted);
    console.log('PASS',kind,browser.version(),'PARTIAL R2 409 GRAPH_PLAN_NOT_VALID');
  }
  try{
    await exercise();
  }catch(error){
    console.error((await page.locator('body').innerText()).slice(0,1200));
    throw error;
  }
}finally{
  await browser?.close();
  if(server.exitCode===null)server.kill();
}
