import {readFileSync,writeFileSync} from 'node:fs';
import {chromium,expect} from '@playwright/test';
import assert from 'node:assert/strict';

const [out,port,space]=process.argv.slice(2);
const origin='http://127.0.0.1:'+port;
const token=readFileSync(0,'ascii');
const browser=await chromium.launch({channel:'chrome',headless:true});
try{
  const page=await browser.newPage({viewport:{width:1440,height:930}});
  page.setDefaultTimeout(12000);
  const calls=[],errors=[];
  page.on('pageerror',e=>errors.push(e.name));
  page.on('response',res=>{
    const path=new URL(res.url()).pathname;
    if(path.startsWith('/api/'))calls.push([res.request().method(),path,res.status()]);
  });
  await page.goto(origin+'/?space='+space+'&view=run');
  await page.locator('#credential').fill(token);
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByText('受管运行与原命令查证',{exact:true}).click();
  const panel=page.getByRole('region',{name:'受管运行查证'});
  const check=panel.getByRole('button',{name:'查证原意向'});
  const confirm=panel.getByRole('button',{name:'确认受管命令'});
  await expect(confirm).toBeDisabled();
  const results=[];
  for(const rule of ['PRESSURE','REALTIME','WINDOW','ALARM','METER']){
    const path='/api/control/spaces/'+space+'/rules/'+rule+'/managed-runs/run-'+rule;
    const cmd=path+'/commands/start-'+rule;
    await panel.getByLabel('规则标识').fill(rule);
    await panel.getByLabel('运行标识').fill('run-'+rule);
    await panel.getByLabel('原请求号').fill('start-'+rule);
    const get=url=>page.waitForResponse(res=>res.url()===origin+url&&res.request().method()==='GET');
    const [receipt,current]=await Promise.all([get(cmd),get(path),check.click()]);
    const pair=[(await receipt.json()).code,(await current.json()).code];
    assert.deepEqual(pair,['COMMAND_NOT_OBSERVED','MANAGED_RUN_NOT_FOUND']);
    results.push([rule,...pair]);
    await expect(panel).toContainText('尚未观察到原命令，结果未知');
    await expect(panel).toContainText('未找到受管运行');
    await expect(confirm).toBeDisabled();
  }
  await panel.screenshot({path:out+'/lookup.png'});
  const managed=calls.filter(([,path])=>path.includes('/managed-runs/'));
  assert.equal(managed.length,10);
  assert.ok(managed.every(([method,,code])=>method==='GET'&&code===404));
  assert.ok(calls.some(([method,path,code])=>method==='GET'&&path.endsWith('/runs')&&code===200));
  assert.deepEqual(errors,[]);
  writeFileSync(out+'/browser.json',JSON.stringify({chrome:browser.version(),node:process.version,
    results,calls,errors,confirmDisabled:true},null,2)+'\n');
}finally{
  await browser.close();
}
