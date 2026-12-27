import {build} from 'vite';
import vue from '@vitejs/plugin-vue';
import {chromium,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {readFileSync,writeFileSync,mkdirSync,mkdtempSync} from 'node:fs';
import {once} from 'node:events';
import {createServer} from 'node:net';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';
import {join} from 'node:path';
import {setTimeout as pause} from 'node:timers/promises';

const [name,port,file]=process.argv.slice(2);
const {TRIAL_LAB:lab,TRIAL_NGINX:nginx,TRIAL_BEARER:token}=process.env;
delete process.env.TRIAL_BEARER;
const material=JSON.parse(readFileSync(file,'utf8'));
const dir=mkdtempSync(join(lab,'proxy-'));
const api='/api/workbench/spaces/plant';
const planPath=api+'/graphs/g/revisions/1/isolated-trial-plan';
const direct='http://127.0.0.1:'+port;
const headers={Authorization:'Bearer '+token};
const commands=createInterface({input:process.stdin});
async function change(action){
  const reply=once(commands,'line');
  process.stdout.write(action+'\n');
  assert.equal((await reply)[0],'ok');
}
const socket=createServer();
socket.listen(0,'127.0.0.1');
await once(socket,'listening');
const proxyPort=socket.address().port;
socket.close();
await once(socket,'close');
const origin='http://127.0.0.1:'+proxyPort;
mkdirSync(join(dir,'logs'));
mkdirSync(join(dir,'temp'));
await build({root:import.meta.dirname,configFile:false,plugins:[vue()],logLevel:'silent',
  build:{outDir:join(dir,'www'),emptyOutDir:false}});
writeFileSync(join(dir,'nginx.conf'),`worker_processes 1;
events { worker_connections 256; }
http {
  types { text/html html; application/javascript js; text/css css; }
  server {
    listen 127.0.0.1:${proxyPort};
    location / { root www; }
    location /api/ { proxy_pass ${direct}; proxy_next_upstream off; }
  }
}`);
const args=['-p',dir.replaceAll('\\','/')+'/', '-c','nginx.conf'];
const instance=spawn(nginx,args,{cwd:dir,windowsHide:true,stdio:['ignore','ignore','inherit']});
let browser;
try{
  const raw=await fetch(direct+planPath,{headers});
  assert.equal(raw.status,200);
  const plan=await raw.json();
  assert.deepEqual(plan.data.plan,material.plan);
  assert.equal((await fetch(direct+planPath)).status,401);
  for(let attempt=0;attempt<60;attempt++){
    try{if((await fetch(origin)).ok)break;}catch{}
    await pause(100);
  }
  assert.equal((await fetch(origin+planPath,{headers:{Authorization:'Bearer '+crypto.randomUUID()}})).status,403);
  assert.deepEqual(await (await fetch(origin+planPath,{headers})).json(),plan);
  browser=await chromium.launch({channel:'chrome'});
  const calls=[],results=[],pages=[],errors=[];
  for(let run=0;run<2;run++){
    const page=await browser.newPage({viewport:{width:1366,height:830}});
    pages.push(page);
    page.setDefaultTimeout(10000);
    page.on('pageerror',error=>errors.push(error.message));
    page.on('response',res=>{
      const path=new URL(res.url()).pathname;
      if(path.startsWith('/api/'))calls.push({path,method:res.request().method(),status:res.status()});
    });
    await page.goto(origin);
    await page.evaluate(({token,material})=>window.startTrial(token,material),{token,material});
    const button=label=>page.getByRole('button',{name:label,exact:true});
    const output=()=>page.waitForResponse(res=>res.url().endsWith('/output'));
    await button('核对脚本').click();
    await button('运行隔离试算').click();
    const detail=output();
    await button('确认提交').click();
    const response=await detail;
    assert.equal(response.status(),200);
    const data=await response.json();
    assert.equal(data.stale,false);
    assert.equal(data.scriptDigest,material.scriptDigest);
    assert.equal(data.report.trial.outputMode,'ISOLATED');
    assert.equal(data.report.passed,true);
    assert.deepEqual(data.output.actual,material.expected);
    assert.ok(data.output.trace.some(row=>row.kind==='RESTART'));
    if(name==='timely')assert.equal(data.output.trace.filter(row=>row.decision==='LATE').length,1);
    if(name==='alarm'){
      const [a,b]=data.output.records.map(record=>JSON.parse(record).value.payload.data.values);
      assert.ok(a.episodeId.data.value);
      assert.equal(a.episodeId.data.value,b.episodeId.data.value);
      assert.notEqual(a.eventId.data.value,b.eventId.data.value);
    }
    await button('关闭').click();
    await expect(page.getByText('输出与预期一致')).toBeVisible();
    const reread=output();
    await button('查证原报告').click();
    assert.deepEqual(await (await reread).json(),data);
    await expect(page.getByText('输出与预期一致')).toBeVisible();
    for(const value of name==='alarm'?['110 秒','200 秒','触发','恢复']:[name==='strict'?'28 ℃':'26 ℃'])
      await expect(page.getByRole('table')).toContainText(value);
    if(name==='timely')await expect(page.locator('.timeline')).toContainText('迟到');
    if(run===0)await page.screenshot({path:join(lab,name+'.png'),fullPage:true});
    results.push(data);
  }
  const [first,second]=results;
  assert.notEqual(first.output.namespace,second.output.namespace);
  assert.notEqual(first.report.reportId,second.report.reportId);
  assert.deepEqual(first.report.trial.plan,second.report.trial.plan);
  await change('advance');
  const stale=pages[0].waitForResponse(r=>r.url().endsWith('/output'));
  await pages[0].getByText('查证原报告').click();
  assert.equal((await (await stale).json()).stale,true);
  await expect(pages[0].getByText(/旧报告失效/)).toBeVisible();
  await expect(pages[0].getByRole('table')).toHaveCount(0);
  assert.equal((await fetch(origin+planPath,{headers})).status,409);
  await change('revoke');
  await pages[1].getByText('查证原报告').click();
  await expect(pages[1].getByRole('alert')).toHaveText('授权已撤回');
  await expect(pages[1].getByRole('table')).toHaveCount(0);
  assert.equal(calls.at(-1).status,403);
  assert.deepEqual(calls.filter(c=>c.method!=='GET').map(c=>c.path),Array(2).fill(api+'/graphs/g/isolated-trials'));
  assert.deepEqual(errors,[]);
  writeFileSync(join(lab,name+'.json'),JSON.stringify({chrome:browser.version(),plan,material,calls,
    checks:{directPlan:200,anonymous:401,invalidBearer:403,oldPlan:409,stale:true,revoked:403},
    runs:results.map(({output:{records,...output},...detail})=>({...detail,output,recordCount:records.length}))
  },null,2)+'\n');
}finally{
  commands.close();
  await browser?.close();
  if(instance.exitCode===null){
    const stop=spawn(nginx,[...args,'-s','stop'],{cwd:dir,windowsHide:true,stdio:'ignore'});
    await once(stop,'exit');
  }
}
