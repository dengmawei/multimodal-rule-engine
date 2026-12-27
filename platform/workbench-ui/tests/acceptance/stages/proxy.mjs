import {spawn,execFileSync} from 'node:child_process';
import {once} from 'node:events';
import {setTimeout as wait} from 'node:timers/promises';
import {createServer} from 'node:net';
import {createInterface} from 'node:readline';
import {resolve} from 'node:path';
import {mkdir,readFile,writeFile,access} from 'node:fs/promises';
import {randomBytes,createHash} from 'node:crypto';
import assert from 'node:assert/strict';
import {chromium,expect} from '@playwright/test';

const [nginx,out,root]=process.argv.slice(2).map(p=>resolve(p));
await access('dist/index.html');
await mkdir(out,{recursive:true});
const token=randomBytes(32).toString('hex');
const host=spawn('java',['@'+root+'/classpath.args','StageHost',root],
  {windowsHide:true,env:{...process.env,STAGE_TEST_TOKEN:token},stdio:['pipe','pipe','inherit']});
const ended=once(host,'exit');
const save=async(name,data)=>writeFile(out+'/'+name+'.json',JSON.stringify(data,null,2)+'\n');
let browser,proxy,stop;
try {
  const lines=createInterface({input:host.stdout});
  let endpoints;
  for await (const line of lines) {
    if (line.startsWith('READY ')) {endpoints=line.split(' ');break;}
  }
  assert.ok(endpoints,'stage host failed');
  const [,control,packages,space]=endpoints;
  await mkdir(root+'/logs');
  await mkdir(root+'/temp');
  const server=createServer().listen(0,'127.0.0.1');
  await once(server,'listening');
  const port=server.address().port;
  const origin='http://127.0.0.1:'+port;
  const conf=`events {}
http {
  types { text/html html; text/css css; application/javascript js; image/svg+xml svg; }
  log_format evidence '$request_method $uri $status $upstream_status';
  access_log logs/access.log evidence;
  server {
    listen 127.0.0.1:${port};
    root "${resolve('dist').replaceAll('\\','/')}";
    location = /workbench-runtime.json { default_type application/json; return 200 '{"pluginOrigin":"http://localhost:59999"}'; }
    location = /api/t05/spaces/${space}/operator-access { proxy_pass ${packages}; }
    location /api/control/ { proxy_pass ${control}; }
    location /internal/ { return 404; }
  }
}`;
  await writeFile(root+'/nginx.conf',conf);
  const args=['-p',root+'/','-c','nginx.conf'],options={cwd:root,windowsHide:true};
  server.close();
  execFileSync(nginx,[...args,'-t'],options);
  proxy=spawn(nginx,args,{...options,stdio:'inherit'});
  const exit=once(proxy,'exit');
  stop=async()=>{
    if (proxy.exitCode==null) execFileSync(nginx,[...args,'-s','quit'],options);
    await exit;
    await writeFile(out+'/proxy.txt',(await readFile(root+'/logs/access.log','utf8')).replaceAll('\r\n','\n'));
  };

  const base='/api/control/spaces/'+space+'/runs';
  await expect.poll(async()=>fetch(origin+'/').then(res=>res.status).catch(()=>0)).toBe(200);
  const get=(path,authorized=true)=>fetch(origin+base+path,{headers:authorized?{Authorization:'Bearer '+token}:{}});
  const progress='/run-1/progress?after=0&limit=16';
  const event='/run-1/events/t5/windows/0/COMPLETE';
  const failures=[];
  for (const [path,status] of [[progress,401],['/absent/progress',404],['/run-1/progress?limit=17',400],
      [event,409],[event+'/at/13501',404]]) {
    const response=await get(path,status!==401);
    assert.equal(response.status,status,path+' '+await response.text());
    failures.push([path,response.status]);
  }
  const first=await (await get(progress)).json();
  const last=await (await get('/run-1/progress?after='+first.nextAfter+'&limit=16')).json();
  assert.equal(first.nextAfter,'16');
  assert.equal(last.nextAfter,'17');
  await save('points',[first.items[0],first.items[15],last.items[0]]);
  browser=await chromium.launch({channel:'chrome',headless:true});
  const page=await browser.newPage({viewport:{width:1440,height:1000}});
  page.setDefaultTimeout(10000);
  const errors=[],calls=[],captures=[];
  page.on('pageerror',error=>errors.push(error.message));
  page.on('response',async res=>{
    const url=new URL(res.url());
    if (!url.pathname.startsWith(base)) return;
    const path=url.pathname.slice(base.length)+url.search;
    calls.push([res.request().method(),path,res.status()]);
    if (path.endsWith('/captures')&&res.ok()) {
      const reply=await res.json().catch(()=>null);
      if (reply) captures.push({reason:reply.reason,hasSample:!!reply.sample});
    }
  });
  const button=name=>page.getByRole('button',{name,exact:true});
  const panel=page.getByRole('region',{name:'分段积压诊断'});
  const proof=page.getByRole('region',{name:'原节点证据'});
  const slider=panel.getByRole('slider');
  const shot=async name=>page.getByRole('region',{name:'运行阶段查询'}).screenshot({path:out+'/'+name+'.png'});
  await page.goto(origin+'/?space='+space+'&view=run');
  await page.locator('#credential').fill(token);
  await button('连接工作台').click();
  await button('定位最近异常').click();
  await expect(panel).toContainText('外发回执未知');
  await expect(slider).toHaveValue('16');
  await expect(page.getByText(/17 个采样点/)).toBeVisible();
  assert.ok(calls.some(([,p])=>p==='/run-1/progress?after=16&limit=16'));
  for (const text of ['来源接管','计算提交','到期动作','投影落后','目标 B','原始备份','3,500 ms',
    '490 笔','1 帧','在途 1','回执未知 1','交付已扫描至 41','5 条','50 ms','1 项']) await expect(panel).toContainText(text);
  const metric=panel.getByLabel('趋势指标');
  await metric.selectOption('age');
  await expect(slider).toHaveAttribute('aria-valuetext','13.5 秒 · 3,500 ms');
  await shot('target');
  await metric.selectOption('count');
  await slider.press('Home');
  await panel.getByRole('button',{name:/来源接管/}).click();
  await expect(panel).toContainText('业务等待');
  await expect(panel).toContainText('54 条');
  const open=button('定位节点 window');
  await open.click();
  await expect(proof).toContainText('等待可信进度');
  await expect(button('限时取样')).toHaveCount(0);
  await shot('waiting');
  await button('返回分段进度').click();
  await panel.getByRole('button',{name:/计算提交/}).click();
  await button('定位全程峰值').click();
  await expect(panel).toContainText('计算未提交');
  await expect(panel).toContainText('6,446 条');
  await open.click();
  await expect(proof).toContainText('13000 ms · 计算未提交');
  await shot('compute');
  await button('返回末点').click();
  await expect(proof).toHaveCount(0);
  await panel.getByRole('button',{name:/目标 B/}).click();
  await open.click();
  await expect(proof).toContainText('28 ℃');
  await button('查证原尝试 B-1').click();
  await expect(proof).toContainText('第 14 秒');
  await expect(proof).toContainText('发送 1 次');
  assert.equal(calls.filter(([,p])=>p.includes('/attempts/')).length,1);
  assert.equal(captures.length,0);
  const fixed=await (await get(event+'/at/13500')).json();
  assert.equal(fixed.data.targets[1].receipt,'UNKNOWN');
  await shot('confirmed');
  // 不发送 stop，单独验证服务端时钟。浏览器 15 秒清除时会主动停止，不能据此判定服务端已过期。
  const poll=async windowId=>{
    const target={operationId:'run-1',graphId:'temperature',runScope:'run-1',version:'v1',ownerEpoch:'8',
      groupId:'U01',eventId:'t5',nodeId:'window'};
    const response=await fetch(origin+base+'/run-1/captures',{method:'POST',
      headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},
      body:JSON.stringify({target,windowId,stop:false})});
    assert.equal(response.status,200);
    return response.json();
  };
  const initial=await poll(null);
  assert.equal(initial.reason,'ACTIVE');
  assert.equal(initial.sample.position,'42');
  const before=performance.now();
  await wait(15100);
  const expired=await poll(initial.windowId);
  assert.deepEqual(expired,{windowId:initial.windowId,reason:'EXPIRED',sample:null});
  const serverExpiry={waitMillis:Math.round(performance.now()-before),reason:expired.reason,hasSample:!!expired.sample};
  const start=button('限时取样');
  await start.click();
  await expect(proof).toContainText('取样中 · 1 条');
  await expect(proof).toContainText('样本已清除 · 0 条',{timeout:20000});
  await shot('expired');
  await expect.poll(()=>captures.some(c=>['EXPIRED','STOPPED'].includes(c.reason))).toBe(true);
  assert.equal(captures.filter(c=>c.hasSample).length,1);
  assert.ok(captures.some(c=>c.reason==='ACTIVE'&&!c.hasSample));
  await start.click();
  await expect(proof).toContainText('取样中 · 1 条');
  await writeFile(root+'/deny-sample','1');
  await expect(panel).toHaveCount(0,{timeout:10000});
  await expect(page.getByText(/无权访问，已清除/)).toBeVisible();
  await expect(page.getByText(/28 ℃/)).toHaveCount(0);
  assert.equal((await get(event+'/at/13500')).status,403);
  assert.equal((await get(progress)).status,200);
  await page.getByLabel('分段观测运行 ID').fill('run-1');
  await button('查询分段进度').click();
  await expect(panel).toBeVisible();
  await open.click();
  await expect(panel).toHaveCount(0);
  await writeFile(root+'/deny-run','1');
  await button('刷新观测').click();
  await expect(page.getByText('没有运行观测权限。').first()).toBeVisible();
  assert.equal((await get(progress)).status,403);
  await page.screenshot({path:out+'/denied.png'});
  assert.deepEqual(errors,[]);
  assert.ok(calls.every(([method,path])=>method==='GET'||path==='/run-1/captures'));
  const hash=async file=>createHash('sha256').update(await readFile(file)).digest('hex');
  await save('checks',{chrome:browser.version(),node:process.version,nginx:await hash(nginx),config:await hash(root+'/nginx.conf'),
    index:await hash('dist/index.html'),lock:await hash('package-lock.json'),failures,calls,captures,serverExpiry,errors,
    original:fixed.data.targets[1],roles:['READ','RUN_VIEW','SAMPLE_RESULT_READ'],host:'controlled'});
  console.log('Chrome + nginx + stage observation passed');
} finally {
  await browser?.close();
  await stop?.();
  host.stdin.end('\n');
  await ended;
}
