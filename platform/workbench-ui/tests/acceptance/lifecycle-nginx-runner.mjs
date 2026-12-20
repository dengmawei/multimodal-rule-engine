import {chromium,expect} from '@playwright/test';
import {readFile,writeFile,access} from 'node:fs/promises';
import assert from 'node:assert/strict';
import {verifyPluginRequests} from './plugin-request-audit.mjs';
const config=JSON.parse(await readFile(process.argv[2],'utf8'));
const facts={scope:'real-Chrome-Nginx-two-services-MySQL-MinIO',steps:[],sessions:[]};let browser,stage='connect';const receipts=[],requests=[],pluginRequests=[];
async function marker(name){for(let n=0;n<300;n++){try{await access(`${config.controlRoot}/${name}`);return;}catch{await new Promise(r=>setTimeout(r,100));}}throw new Error('owned-process-control-timeout');}
try{
  browser=await chromium.launch({channel:'chrome',headless:true});const page=await browser.newPage();
  page.on('request',req=>{const url=new URL(req.url());if(url.origin===config.pluginOrigin)pluginRequests.push(req);
    if(req.method()==='POST'&&/\/(disable|revalidate|remove)$/.test(url.pathname))requests.push(url.pathname);});
  page.on('response',res=>{if(res.request().method()==='POST'&&new URL(res.url()).pathname.endsWith('/preview-sessions'))receipts.push(res.json().then(row=>facts.sessions.push({sessionId:row.sessionId})));});
  const login=async(token=config.userToken)=>{await page.goto(config.managementOrigin);await page.getByLabel('空间 ID').fill(config.spaceId);await page.getByLabel('测试访问凭据').fill(token);await page.getByRole('button',{name:'连接工作台',exact:true}).click();await page.getByRole('button',{name:'算子管理',exact:true}).click();
  await expect(page.getByRole('heading',{name:'算子目录'})).toBeVisible();};
  stage='read-only-permission';await login(config.readerToken);await page.locator('.operator-card').first().click();await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible({timeout:30000});
  await expect(page.frameLocator('iframe[title="算子配置页面"]').locator('#apply')).toBeDisabled();
  await page.getByRole('button',{name:'管理',exact:true}).first().click();
  const manager=page.getByRole('region',{name:'算子包管理'});
  await manager.getByLabel('操作原因',{exact:true}).fill('只读账户拒绝验证');await manager.locator('input[type=checkbox]').check();
  await manager.getByRole('button',{name:'禁用算子包',exact:true}).click();await expect(manager.getByTestId('management-operation')).toContainText('请求未完成');
  await expect(manager.getByTestId('management-operation')).toContainText('FORBIDDEN');
  await page.getByRole('button',{name:'关闭预览',exact:true}).click();await expect(page.getByText('服务已确认释放',{exact:true})).toHaveCount(1,{timeout:20000});facts.steps.push(stage);
  await login();await page.locator('.operator-card').first().click();await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible({timeout:30000});
  const frame=page.frameLocator('iframe[title="算子配置页面"]');await frame.locator('#factor').fill('0.000000000000000001');await frame.locator('#apply').click();await frame.locator('#validate').click();await expect(frame.locator('#result')).toHaveText('VALID:');
  await page.getByRole('button',{name:'重新加载页面',exact:true}).click();await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible({timeout:30000});await expect(frame.locator('#factor')).toHaveValue('0.000000000000000001');facts.steps.push('nginx-page-bridge-schema-and-reload');
  await page.getByRole('button',{name:'管理',exact:true}).first().click();
  async function approve(){await manager.getByLabel('操作原因',{exact:true}).fill('本轮真实管理链路验收');await manager.locator('input[type=checkbox]').check();}
  stage='disable-response-lost';
  // 丢弃真实服务已提交的响应，不伪造成功；随后只能用原请求查询持久事实。
  await page.route('**/disable',async route=>{const response=await route.fetch();assert.equal(response.status(),200);await response.dispose();await route.abort('failed');});
  await approve();await manager.getByRole('button',{name:'禁用算子包',exact:true}).click();await expect(manager.getByTestId('management-operation')).toContainText('结果未知');
  facts.disableRequest=await manager.getByTestId('management-request').textContent();await page.unroute('**/disable');
  await manager.getByRole('button',{name:'查询管理原操作',exact:true}).click();await expect(manager.getByTestId('management-operation')).toContainText('操作已完成');
  await expect(page.getByText('只读',{exact:true})).toBeVisible({timeout:15000});await expect(frame.locator('#apply')).toBeDisabled();facts.steps.push(stage);
  stage='revalidate-real-new-attempt';await approve();await expect(manager.getByRole('button',{name:'重验并启用',exact:true})).toBeEnabled({timeout:15000});await manager.getByRole('button',{name:'重验并启用',exact:true}).click();
  await expect(manager.getByTestId('management-operation')).toContainText('重验请求已接纳');facts.revalidationRequest=await manager.getByTestId('management-request').textContent();
  await expect(async()=>{await page.getByRole('button',{name:'刷新目录',exact:true}).click();await expect(page.locator('.operator-card').first()).toBeEnabled();}).toPass({timeout:45000});
  await manager.getByRole('button',{name:'刷新验证历史',exact:true}).click();await expect(manager.locator('li')).toHaveCount(2,{timeout:10000});
  await expect(page.getByText('只读',{exact:true})).toBeVisible();await expect(frame.locator('#apply')).toBeDisabled();
  await manager.getByRole('button',{name:'查看本次报告'}).first().click();await expect(manager.locator('details')).toContainText('packageDigest');
  facts.steps.push(stage);
  stage='remove-through-ui';await approve();await manager.getByRole('button',{name:'移除算子包',exact:true}).click();
  await expect(manager.getByTestId('management-operation')).toContainText('服务端已确认接纳');facts.removalRequest=await manager.getByTestId('management-request').textContent();
  await expect(async()=>{await manager.getByRole('button',{name:'查询管理原操作',exact:true}).click();await expect(manager.getByTestId('management-operation')).toContainText('材料已清理；移除墓碑保留');}).toPass({timeout:45000});
  await expect(page.locator('iframe')).toHaveCount(0,{timeout:15000});await expect(page.locator('.operator-card')).toHaveCount(0);facts.steps.push(stage);
  await page.screenshot({path:config.screenshotFile,fullPage:true});
  stage='package-service-down-query';await writeFile(`${config.controlRoot}/stop-package`,'requested');await marker('package-down');
  await manager.getByRole('button',{name:'查询管理原操作',exact:true}).click();await expect(manager.getByTestId('management-operation')).toContainText('结果未知');
  await writeFile(`${config.controlRoot}/restart-package`,'requested');await marker('package-restarted');facts.steps.push(stage);
  stage='reload-original-request-after-restart';await login();await manager.getByLabel('原操作类型').selectOption('remove');await manager.getByLabel('原请求 ID').fill(facts.removalRequest);
  await manager.getByRole('button',{name:'按原请求查询',exact:true}).click();await expect(manager.getByTestId('management-operation')).toContainText('材料已清理；移除墓碑保留');facts.steps.push(stage);
  await Promise.all(receipts);assert.equal(facts.sessions.length,3);facts.pluginRequestsWithCompleteHeaders=await verifyPluginRequests(pluginRequests);
  assert.equal(requests.filter(x=>x.endsWith('/disable')).length,2);assert.equal(requests.filter(x=>x.endsWith('/revalidate')).length,1);assert.equal(requests.filter(x=>x.endsWith('/remove')).length,1);
  facts.managementMutationCounts={disableAccepted:1,disableDenied:1,revalidate:1,remove:1};facts.noManagementCredentialOnPluginRequests=true;facts.browserVersion=browser.version();facts.complete=true;
}catch(error){facts.complete=false;facts.failedStage=stage;facts.failureType=error.name;await writeFile(config.privateFailureFile,String(error.stack));process.exitCode=1;}
finally{await browser?.close();await writeFile(config.evidenceFile,JSON.stringify(facts,null,2));console.log(JSON.stringify({complete:facts.complete,stage}));}
