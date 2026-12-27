// 复用隔离场景。只有准备数据的账户发布范围和调班，读者从画布经过真实代理核对。
import {chromium,expect} from '@playwright/test';
import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {join,dirname} from 'node:path';

const [origin,file,output]=process.argv.slice(2);
assert.match(origin,/^http:\/\/127\.0\.0\.1:\d+$/);
const json=path=>JSON.parse(readFileSync(path,'utf8'));
const {tokens,spaceId}=json(file);
const base='/api/control/spaces/'+spaceId+'/assets';
const path='/metering/ASSET/A';
for(const [name,sample] of [['车间用电','scope'],['一线调班','calendar-v4']]){
  const resource=json(join(dirname(file),sample+'.json'));
  const response=await fetch(origin+base+path+'/publish',{method:'POST',redirect:'error',
    headers:{Authorization:'Bearer '+tokens.assets,'Content-Type':'application/json'},
    body:JSON.stringify({name,resource}),signal:AbortSignal.timeout(15000)});
  assert.equal(response.status,200);
}
const browser=await chromium.launch({channel:'chrome',headless:true,args:['--no-proxy-server']});
const report={chrome:browser.version(),posts:2,reads:[],denied:[],unexpectedWrites:0};
const login=async role=>{
  const page=await browser.newPage({viewport:{width:1366,height:1000}});
  page.setDefaultTimeout(15000);
  page.on('response',response=>{
    if(!response.url().startsWith(origin+base))return;
    if(response.request().method()!=='GET')report.unexpectedWrites++;
    report[role==='viewer'?'reads':'denied'].push([response.url().slice((origin+base).length),response.status()]);
  });
  await page.goto(origin+'/?space='+spaceId+'&view=graph');
  await page.locator('#credential').fill(tokens[role]);
  const click=name=>page.getByRole('button',{name,exact:true}).click();
  await click('连接工作台');
  await click('电量核对');
  await click('已发布资源');
  return {page,click,panel:page.getByRole('dialog',{name:'电量核对'})};
};
try{
  const {page,click,panel}=await login('viewer');
  const text=value=>expect(panel).toContainText(value,{timeout:15000});
  await page.getByLabel('资产位置').selectOption({label:'设备A · A'});
  await expect(page.getByLabel('日历版本')).toHaveValue('line/3');
  await click('预览所选版本');
  await text('资产继承 · lineA');
  await text('夜班 · 720 分钟');
  await text('含检修');
  await page.getByLabel('日历版本').selectOption('line/4');
  await click('预览所选版本');
  await page.getByLabel('定位日期').selectOption('2026-01-18');
  await text('白班 · 780 分钟');
  await text('夜班 · 660 分钟');
  for(const name of ['A','B'])await panel.getByRole('checkbox',{name,exact:true}).check();
  for(const name of ['M11','M12'])await panel.getByRole('checkbox',{name:new RegExp('^'+name)}).check();
  await text('所选表可加');
  await panel.getByRole('checkbox',{name:/^M01/}).check();
  await text('总表与所含分表不能相加');
  await panel.screenshot({path:join(output,'coverage.png')});
  await page.getByLabel('日历版本').selectOption('line/3');
  await click('预览所选版本');
  await text('夜班 · 720 分钟');
  await click('返回画布');
  await expect(panel).toHaveCount(0);
  const blocked=await login('denied');
  await expect(blocked.panel).toContainText('没有计量资源查看权限',{timeout:15000});
  await expect(blocked.panel.getByLabel('资产位置')).toHaveCount(0);
  assert.deepEqual(report.denied,[['',403]]);
  const cal=path+'/PRODUCTION_CALENDAR/line/',scope=path+'/METERING_SCOPE/workshop/1';
  assert.deepEqual(report.reads,['',path,cal+'3',scope,cal+'4',scope,cal+'3',scope].map(p=>[p,200]));
  assert.equal(report.unexpectedWrites,0);
  writeFileSync(join(output,'checks.json'),JSON.stringify(report,null,2)+'\n');
  console.log('PASS precise reads V3 / V4 / V3, scope conflict, read denial');
}finally{await browser.close();}
