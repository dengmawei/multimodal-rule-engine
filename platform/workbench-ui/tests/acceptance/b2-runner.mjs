import {chromium,expect} from '@playwright/test';
import {createServer,request as proxyRequest} from 'node:http';
import {readFile,writeFile} from 'node:fs/promises';
import {resolve,sep} from 'node:path';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';

// Acceptance-only static/proxy harness. Real services own all business responses and references.
// Private input is outside the repository; never print browser errors containing resource URLs.
const config=JSON.parse(await readFile(process.argv[2],'utf8'));
const facts={scope:'real-B2-Chrome-Java-MySQL-MinIO; local-static-proxy-not-Nginx',steps:[],sessions:[]};
const dist=resolve('dist');let browser,server,stage='prepare';const captured=[];let leaked=false;
try{
  server=createServer(async(req,res)=>{
    try{
      const path=new URL(req.url,config.managementOrigin).pathname;
      if(path==='/workbench-runtime.json'){res.setHeader('Content-Type','application/json');return res.end(JSON.stringify({pluginOrigin:config.pluginOrigin}));}
      if(path.startsWith('/api/t05/')||path.startsWith('/api/t08/')||path.startsWith('/api/workbench/')){
        const target=new URL(req.url,config.workbenchOrigin);
        const proxy=proxyRequest(target,{method:req.method,headers:{'content-type':'application/json',accept:'application/json',...(req.headers.authorization?{authorization:req.headers.authorization}:{})}},reply=>{
          res.writeHead(reply.statusCode,{'content-type':reply.headers['content-type']??'application/json','cache-control':'no-store'});reply.pipe(res);
        });proxy.on('error',()=>{res.statusCode=503;res.end('{"code":"ACCEPTANCE_PROXY_UNAVAILABLE"}');});req.pipe(proxy);return;
      }
      if(req.method!=='GET'||(path!=='/'&&!/^\/assets\/[A-Za-z0-9._-]+\.(js|css)$/.test(path))){res.statusCode=404;return res.end();}
      const file=resolve(dist,path==='/'?'index.html':path.slice(1));if(!file.startsWith(dist+sep))throw new Error('path');
      res.setHeader('Content-Type',path.endsWith('.js')?'text/javascript':path.endsWith('.css')?'text/css':'text/html;charset=UTF-8');
      res.setHeader('Cache-Control','no-store');res.end(await readFile(file));
    }catch{res.statusCode=500;res.end('acceptance static resource unavailable');}
  });
  await new Promise((yes,no)=>{server.once('error',no);server.listen(new URL(config.managementOrigin).port,'127.0.0.1',yes);});
  browser=await chromium.launch({channel:'chrome',headless:true});const page=await browser.newPage();
  page.on('request',req=>{if(new URL(req.url()).origin===config.pluginOrigin){const headers=req.headers();if(headers.authorization||headers.cookie)leaked=true;}});
  page.on('response',response=>{
    if(response.request().method()==='POST'&&new URL(response.url()).pathname.endsWith('/preview-sessions'))
      captured.push(response.json().then(value=>{facts.sessions.push({sessionId:value.sessionId,pageInstanceId:value.pageInstanceId});}));
  });
  stage='connect';await page.goto(config.managementOrigin);await page.getByLabel('空间 ID').fill(config.spaceId);
  await page.getByLabel('测试访问凭据').fill(config.userToken);await page.getByRole('button',{name:'连接工作台',exact:true}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
  await expect(page.getByRole('heading',{name:'算子目录'})).toBeVisible();facts.steps.push(stage);
  stage='real-page';await page.locator('.operator-card').first().click();await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible({timeout:30000});facts.steps.push(stage);
  const frame=page.frameLocator('iframe[title="算子配置页面"]');
  stage='invalid-schema';await frame.locator('#invalid').click();await frame.locator('#validate').click();await expect(frame.locator('#result')).toHaveText('INVALID:/factor',{timeout:15000});facts.steps.push(stage);
  stage='valid-exact-config';await frame.locator('#factor').fill('0.000000000000000001');await frame.locator('#apply').click();await frame.locator('#validate').click();
  await expect(frame.locator('#result')).toHaveText('VALID:',{timeout:15000});await expect(page.getByTestId('draft-json')).toContainText('9223372036854775807');facts.steps.push(stage);
  stage='fresh-page-reload';await page.getByRole('button',{name:'重新加载页面'}).click();await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible({timeout:30000});
  await expect(frame.locator('#factor')).toHaveValue('0.000000000000000001');await frame.locator('#validate').click();await expect(frame.locator('#result')).toHaveText('VALID:',{timeout:15000});facts.steps.push(stage);
  if(config.disableAfterReload){
    stage='real-disable';
    const headers={authorization:`Bearer ${config.userToken}`,'content-type':'application/json'};
    const catalogResponse=await fetch(`${config.workbenchOrigin}/api/t05/spaces/${config.spaceId}/catalog/${config.packageDigest}`,{headers});assert.equal(catalogResponse.status,200);
    const before=await catalogResponse.json();const requestId=randomUUID();
    const body=JSON.stringify({requestId,expectedGeneration:before.catalogGeneration,reason:'T08 isolated acceptance'});
    const url=`${config.workbenchOrigin}/api/t08/spaces/${config.spaceId}/catalog/${config.packageDigest}/disable`;
    const submitted=await fetch(url,{method:'POST',headers,body});assert.equal(submitted.status,200);await submitted.arrayBuffer(); // Intentionally discard action receipt.
    const lookup=await fetch(`${config.workbenchOrigin}/api/t08/spaces/${config.spaceId}/action-requests/${requestId}`,{headers});assert.equal(lookup.status,200);
    const action=await lookup.json();assert.equal(action.status,'SUCCEEDED');assert.equal(action.packageDigest,config.packageDigest);
    const replay=await fetch(url,{method:'POST',headers,body});assert.equal(replay.status,200);assert.deepEqual(await replay.json(),action);
    await expect(page.getByText('只读',{exact:true})).toBeVisible({timeout:15000});await expect(frame.locator('#apply')).toBeDisabled();await expect(frame.locator('#invalid')).toBeDisabled();
    await frame.locator('#validate').click();await expect(frame.locator('#result')).toHaveText('VALID:',{timeout:15000});
    await expect(page.getByTestId('draft-json')).toContainText('0.000000000000000001');
    facts.disableAction=action;facts.steps.push(stage);
  }
  stage='real-close';await page.getByRole('button',{name:'关闭预览',exact:true}).click();await expect(page.locator('iframe')).toHaveCount(0);
  await expect(page.getByText('服务已确认释放',{exact:true})).toHaveCount(2,{timeout:30000});facts.steps.push(stage);
  await Promise.all(captured);assert.equal(facts.sessions.length,2);assert.notEqual(facts.sessions[0].pageInstanceId,facts.sessions[1].pageInstanceId);
  assert.equal(leaked,false);assert.deepEqual(await page.evaluate(()=>Object.keys(localStorage)),[]);
  facts.noManagementCredentialOnPluginRequests=true;facts.browserVersion=browser.version();facts.complete=true;
}catch(error){facts.complete=false;facts.failedStage=stage;facts.failureType=error.name;
  await writeFile(config.privateFailureFile,String(error.stack));process.exitCode=1;
}finally{
  await browser?.close();if(server){server.closeAllConnections();await new Promise(resolve=>server.close(resolve));}
  await writeFile(config.evidenceFile,JSON.stringify(facts,null,2));console.log(JSON.stringify({complete:facts.complete,stage,sessionCount:facts.sessions.length}));
}
