import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir, writeFile } from 'node:fs/promises';

// Browser experiment only. These fixtures do not emulate installation, grant or release ACKs.
let managementServer,pluginServer,managementOrigin,pluginOrigin;
const requests=[];
const resourcePath=`/plugin/t06/space/grant/${'A'.repeat(43)}/frontend/index.html`;
const policy=await readFile(new URL('../../src/preview/frame-policy.js',import.meta.url),'utf8');
const csp=()=>`default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'none'; worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors ${managementOrigin}`;

function hostPage() {
  return `<!doctype html><html><head><meta charset="utf-8"><title>V04 source boundary fixture</title></head><body><h1>V04 source boundary</h1><main id="frames"></main>
  <script type="module">
    import {configurePluginFrame,listenToPluginFrame} from '/frame-policy.js';
    window.managementMemoryCredential='fixture-management-only';
    window.accepted=[]; window.observed=[];
    window.addEventListener('message',e=>{if(e.data && typeof e.data.kind==='string') window.observed.push(e.data.kind)});
    const frame=document.createElement('iframe'); frame.id='plugin'; frame.title='Trusted plugin fixture';
    configurePluginFrame(frame,{managementOrigin:${JSON.stringify(managementOrigin)},pluginOrigin:${JSON.stringify(pluginOrigin)},resourceUrl:${JSON.stringify(pluginOrigin+resourcePath)}});
    window.stopBridge=listenToPluginFrame(window,frame,${JSON.stringify(pluginOrigin)},e=>window.accepted.push(e.data));
    document.querySelector('#frames').append(frame);
    for(const [id,url] of [['other-source',${JSON.stringify(pluginOrigin+'/other-source')}],['wrong-origin','/wrong-origin']]) {
      const other=document.createElement('iframe'); other.id=id; other.title=id; other.src=url; document.querySelector('#frames').append(other);
    }
  </script></body></html>`;
}
function pluginPage() {
  return `<!doctype html><html><head><meta charset="utf-8"></head><body><button id="emit">Send probe</button><div id="config">Custom configuration fixture</div>
  <script>
    const target=${JSON.stringify(managementOrigin)};
    let parentAccess='denied',credentialAccess='denied';
    try{parent.document.body.dataset.compromised='yes';parentAccess='allowed'}catch{}
    try{credentialAccess=parent.managementMemoryCredential}catch{}
    window.probe={kind:'trusted-source',parentAccess,credentialAccess,cookie:document.cookie,referrer:document.referrer,frameElementVisible:frameElement!==null};
    parent.postMessage(window.probe,target);
    parent.postMessage({kind:'wrong-target'},'https://unrelated.invalid');
    fetch(target+'/_blocked-fetch',{credentials:'include'}).catch(()=>{});
    try { new Worker('/_blocked-worker.js'); } catch {}
    const form=document.createElement('form'); form.action=target+'/_blocked-form'; document.body.append(form); form.submit();
    try { window.open(target+'/_blocked-popup'); } catch {}
    document.querySelector('#emit').onclick=()=>parent.postMessage({kind:'after-dispose'},target);
  </script></body></html>`;
}
function start(handler) {
  const server=createServer(handler);
  return new Promise(resolve=>server.listen(0,'127.0.0.1',()=>resolve(server)));
}
test.beforeAll(async()=>{
  managementServer=await start((req,res)=>{
    requests.push({side:'management',path:req.url,cookie:req.headers.cookie??'',authorization:req.headers.authorization??''});
    res.setHeader('Cache-Control','no-store'); res.setHeader('X-Content-Type-Options','nosniff');
    if(req.url==='/frame-policy.js') { res.setHeader('Content-Type','text/javascript'); return res.end(policy); }
    res.setHeader('Content-Type','text/html;charset=UTF-8');
    if(req.url==='/wrong-origin') return res.end(`<script>parent.postMessage({kind:'wrong-origin'},location.origin)</script>`);
    if(req.url==='/') { res.setHeader('Set-Cookie','management_session=fixture-management-cookie; HttpOnly; SameSite=Lax; Path=/'); return res.end(hostPage()); }
    res.statusCode=404; res.end();
  });
  managementOrigin=`http://localhost:${managementServer.address().port}`;
  pluginServer=await start((req,res)=>{
    requests.push({side:'plugin',path:req.url,cookie:req.headers.cookie??'',authorization:req.headers.authorization??'',referer:req.headers.referer??''});
    res.setHeader('Cache-Control','no-store'); res.setHeader('X-Content-Type-Options','nosniff'); res.setHeader('Referrer-Policy','no-referrer');
    res.setHeader('Content-Security-Policy',csp()); res.setHeader('Content-Type','text/html;charset=UTF-8');
    if(req.url===resourcePath) return res.end(pluginPage());
    if(req.url==='/other-source') return res.end(`<script>parent.postMessage({kind:'other-source'},${JSON.stringify(managementOrigin)})</script>`);
    res.statusCode=404; res.end();
  });
  pluginOrigin=`http://127.0.0.1:${pluginServer.address().port}`;
});
test.afterAll(async()=>{
  for(const server of [managementServer,pluginServer]) if(server) await new Promise(resolve=>server.close(resolve));
});

test('V04: real Chrome separates management credentials, DOM and undeclared network activity',async({page,browser})=>{
  await page.goto(managementOrigin);
  await expect.poll(()=>page.evaluate(()=>window.accepted?.length??0)).toBe(1);
  const probe=await page.evaluate(()=>window.accepted[0]);
  expect(probe).toEqual({kind:'trusted-source',parentAccess:'denied',credentialAccess:'denied',cookie:'',referrer:'',frameElementVisible:false});
  await expect(page.locator('body')).not.toHaveAttribute('data-compromised','yes');
  await expect.poll(()=>page.evaluate(()=>window.observed.includes('other-source')&&window.observed.includes('wrong-origin'))).toBe(true);
  expect(await page.evaluate(()=>window.accepted.map(item=>item.kind))).toEqual(['trusted-source']);
  expect(await page.evaluate(()=>window.observed.includes('wrong-target'))).toBe(false);
  const pluginRequests=requests.filter(item=>item.side==='plugin'&&item.path===resourcePath);
  expect(pluginRequests.length).toBeGreaterThan(0);
  for(const request of pluginRequests) { expect(request.cookie).toBe(''); expect(request.authorization).toBe(''); expect(request.referer).toBe(''); }
  expect(requests.filter(item=>item.path.startsWith('/_blocked'))).toEqual([]);
  const contextCookies=await page.context().cookies(managementOrigin);
  expect(contextCookies.some(cookie=>cookie.name==='management_session'&&cookie.httpOnly)).toBe(true);
  await page.evaluate(()=>window.stopBridge());
  const probeButton=page.frameLocator('#plugin').locator('#emit');
  expect(await probeButton.evaluate(button=>typeof button.onclick)).toBe('function');
  // 用键盘激活跨来源 iframe 内的按钮，避免指针命中波动干扰桥接销毁验证。
  await probeButton.evaluate(button=>{window.probeClickCount=0;button.addEventListener('click',event=>{if(event.isTrusted)window.probeClickCount++;});});
  await probeButton.press('Enter');
  expect(await probeButton.evaluate(()=>window.probeClickCount),'fixture button must receive one trusted activation').toBe(1);
  await expect.poll(()=>page.evaluate(()=>window.observed.includes('after-dispose'))).toBe(true);
  expect(await page.evaluate(()=>window.accepted.map(item=>item.kind))).toEqual(['trusted-source']);
  await mkdir(new URL('../../../evidence/t06/browser/',import.meta.url),{recursive:true});
  await writeFile(new URL('../../../evidence/t06/browser/v04-facts.json',import.meta.url),JSON.stringify({
    scope:'V04-real-browser-fixtures-only-not-B2-or-Nginx',browser:browser.version(),managementOrigin,pluginOrigin,
    hostOnlyManagementCookieVerified:true,noManagementCredentialInPluginRequests:true,parentAccessDenied:true,
    wrongOriginAndWrongWindowRejected:true,undeclaredNetworkRequests:0,disposedListenerRejectsLateMessage:true,
    limitations:['trusted plugins share plugin origin','host-only management cookies required','no production identity','no Nginx','not complete SDK bridge'],
  },null,2));
});
