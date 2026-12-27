import {test,expect} from '@playwright/test';
import {writeFileSync} from 'node:fs';
import {createServer} from 'vite';
import {scenario} from '../fixtures/trial-sources.mjs';
import {message} from '../fixtures/window-sources.mjs';

let vite,origin;
test.beforeAll(async()=>{
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false},cacheDir:'node_modules/.vite-trial'});
  await vite.listen();
  origin='http://127.0.0.1:'+vite.httpServer.address().port;
});
test.afterAll(async()=>vite?.close());

const button=(page,name)=>page.getByRole('button',{name,exact:true});
async function open(page,{alarm=false,unknown=false,denied=false,mismatch=false,passed=true,change=()=>{}}={}){
  const fixture=scenario(alarm);
  if(mismatch)fixture.rows[0].value=0;
  change(fixture);
  const calls=[],errors=[],trials=new Map();
  page.on('pageerror',error=>errors.push(error.message));
  await page.route(origin+'/api/**',async route=>{
    const req=route.request();
    const path=new URL(req.url()).pathname;
    const body=req.postDataJSON();
    calls.push({path,method:req.method(),body});
    if(denied)return route.fulfill({status:403,json:{code:'ACCESS_DENIED'}});
    const trial=body?.data??trials.get(path.split('/').at(-1));
    if(!trial)return route.fulfill({status:404,json:{}});
    trials.set(trial.request.requestId,trial);
    if(unknown&&body){
      const receipt=message('trial-unknown');
      receipt.data.request=trial.request;
      return route.fulfill({json:receipt,status:202});
    }
    const response=message('report');
    Object.assign(response.data,{trial,passed,reportId:'report-'+trials.size,actualOutputId:'actual-'+trials.size});
    return route.fulfill({json:response});
  });
  await page.addInitScript(data=>window.fixture=data,fixture);
  await page.goto(origin+'/tests/fixtures/trial-host.html');
  if(fixture.context.authorized)await expect(button(page,'载入样本')).toBeVisible();
  else await expect(page.getByRole('alert')).toHaveText('访问权限已撤回');
  return {calls,errors,fixture};
}

async function run(page){
  await button(page,await page.getByRole('table').isVisible()?'重新核对脚本':'核对脚本').click();
  await button(page,'运行隔离试算').click();
  await button(page,'确认提交').click();
}

async function confirm(page){
  await expect(page.getByRole('dialog')).toContainText('已收到隔离报告');
  await button(page,'关闭').click();
  await expect(page.getByRole('table')).toBeVisible();
}

async function capture(page,name,calls){
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  if(!process.env.TRIAL_EVIDENCE)return;
  const path=process.env.TRIAL_EVIDENCE+'/'+name;
  await page.mouse.move(0,0);
  await page.screenshot({path:path+'.png',fullPage:true,animations:'disabled'});
  const evidence={
    environment:'Chrome 固定响应，仅记录页面和拦截的接口请求，未连接正式服务',
    calls,
    steps:await page.locator('.timeline button').evaluateAll(buttons=>buttons.map(button=>{
      const [order,clock,action]=Array.from(button.children,child=>child.innerText.trim());
      return {order:Number(order),clock,action};
    })),
    report:await page.locator('.report p').filter({hasText:'实际输出'}).innerText(),
    comparison:await page.locator('tbody tr').evaluateAll(rows=>rows.map(row=>
      Array.from(row.cells,cell=>cell.innerText)))
  };
  writeFileSync(path+'.json',JSON.stringify(evidence,null,2)+'\n');
}

test('逐步接管 26 / 28 ℃，原修订复跑、定位返回、样本失效、旧序号拒绝',async({page})=>{
  await page.setViewportSize({width:1366,height:768});
  const {calls,errors,fixture}=await open(page);
  await expect(page.getByText(/所需能力/)).toContainText('TRUSTED_PROGRESS');
  await page.getByText('上下游依赖与版本').click();
  await expect(page.getByText(/资源快照/)).toContainText('assets-3');
  await page.getByText('上下游依赖与版本').click();
  for(const step of fixture.resolved.steps){
    await page.getByLabel('动作').selectOption(step.kind);
    await page.getByLabel(/^(接管|执行)时间/).fill(String(step.at/1000));
    if(step.kind==='sample'){
      await page.getByLabel('测点').selectOption(step.point);
      await page.getByLabel('采样时间').fill(String(step.sampled/1000));
      await page.getByLabel('读数（').fill(String(step.value));
    }
    if(step.kind==='progress')await page.getByLabel('进度至').fill('10');
    await button(page,'追加一步').click();
  }
  await expect(page.locator('.cursor')).toContainText('时钟 13 秒');
  await expect(page.locator('.cursor')).toContainText('进度 10 秒');
  await run(page);
  await confirm(page);
  await expect(page.getByRole('table')).toContainText('26 ℃');
  await expect(page.getByRole('table')).toContainText('28 ℃');
  await expect(page.getByRole('row').filter({hasText:'12 秒'})).toContainText('等待');
  await expect(page.getByText('输出与预期一致')).toBeVisible();
  await page.locator('.timeline button').nth(4).click();
  await page.getByRole('button',{name:/D1.temperature/}).first().click();
  await expect(page.getByText('定位 window / D1')).toBeVisible();
  await button(page,'隔离试算视图').click();
  await expect(page.locator('.cursor')).toContainText('进度 未提供');
  await expect(page.locator('.reason')).toContainText('已接管第 5 秒读数');
  await expect(page.getByText(/报告 report-1/)).toBeVisible();
  await run(page);
  await confirm(page);
  await capture(page,'window',calls);
  expect(calls).toHaveLength(2);
  expect(calls[0].body.data.request.requestId).not.toEqual(calls[1].body.data.request.requestId);
  for(const call of calls){
    const expected=message('trial');
    expected.data.request.requestId=call.body.data.request.requestId;
    expect(call).toEqual({method:'POST',path:'/api/workbench/spaces/demo/graphs/temperature/isolated-trials',body:expected});
  }
  await button(page,'撤回末步').click();
  await expect(page.getByText(/旧报告失效/)).toBeVisible();
  await expect(page.getByRole('table')).toHaveCount(0);
  await button(page,'核对脚本').click();
  await expect(page.getByRole('alert')).toContainText('未提交');
  await button(page,'载入样本').click();
  await run(page);
  await confirm(page);
  await button(page,'修改参数').click();
  await expect(page.getByText(/旧报告失效/)).toBeVisible();
  await expect(page.getByRole('table')).toHaveCount(0);
  await expect(page.getByRole('alert')).toContainText('当前修订不符');
  expect(calls).toHaveLength(3);
  expect(errors).toEqual([]);
});

test('告警缺测中断、重启、原修订复跑与窄屏观察',async({page})=>{
  await page.setViewportSize({width:390,height:844});
  const {calls,errors}=await open(page,{alarm:true});
  await page.evaluate(()=>document.documentElement.dataset.theme='dark');
  await button(page,'载入样本').click();
  await expect(page.locator('.timeline button').filter({hasText:'缺测'})).toHaveCount(2);
  await expect(page.locator('.timeline button').filter({hasText:'模拟重启'})).toContainText('105 秒');
  await expect(page.locator('option[value=progress]')).toBeDisabled();
  for(let i=0;i<2;i++){
    await run(page);
    await confirm(page);
    await expect(page.getByRole('row').filter({hasText:'计时中断'})).toHaveCount(2);
    await expect(page.getByRole('row').filter({hasText:'110 秒'})).toContainText('触发');
    await expect(page.getByRole('row').filter({hasText:'200 秒'})).toContainText('恢复');
    await expect(page.getByText('输出与预期一致')).toBeVisible();
  }
  await capture(page,'alarm-mobile',calls);
  expect(calls.map(c=>c.body.data.request.base.graphRevision)).toEqual(['8','8']);
  expect(calls.every(c=>c.path.endsWith('/graphs/alarm/isolated-trials')&&c.body.data.outputMode==='ISOLATED')).toBe(true);
  await button(page,'退出会话').click();
  await expect(page.getByRole('table')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('未知后只读原请求，零值与预期不符，禁止伪成功',async({page})=>{
  const {calls,errors}=await open(page,{unknown:true,mismatch:true});
  await button(page,'载入样本').click();
  await run(page);
  await expect(button(page,'查证原请求')).toBeVisible();
  await button(page,'关闭').click();
  await expect(button(page,'核对脚本')).toBeDisabled();
  await expect(button(page,'撤回末步')).toBeDisabled();
  await page.getByRole('button',{name:/查看请求/}).click();
  await button(page,'查证原请求').click();
  await confirm(page);
  expect(calls).toHaveLength(2);
  expect(calls[1]).toEqual({method:'GET',body:null,
    path:'/api/workbench/spaces/demo/trial-requests/'+calls[0].body.data.request.requestId});
  await expect(page.getByText('输出与预期不符')).toBeVisible();
  await expect(page.getByRole('cell',{name:/^0 ℃/})).toHaveText('0 ℃ · 定稿（差异）');
  expect(errors).toEqual([]);
});

test('403 清除受限数据，不能继续查证',async({page})=>{
  const {calls,errors}=await open(page,{denied:true});
  await button(page,'载入样本').click();
  await run(page);
  await expect(page.getByRole('alert')).toHaveText('访问权限已撤回');
  await expect(page.getByText(/D1.temperature/)).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(calls).toHaveLength(1);
  expect(errors).toEqual([]);
});

test('即使输出相符，服务报告失败仍显示失败',async({page})=>{
  const {calls,errors}=await open(page,{passed:false});
  await button(page,'载入样本').click();
  await run(page);
  await confirm(page);
  await expect(page.getByText('试算失败')).toBeVisible();
  await expect(page.getByText('输出与预期一致')).toHaveCount(0);
  expect(calls).toHaveLength(1);
  expect(errors).toEqual([]);
});

for(const [name,change] of [
  ['未保存',({context})=>context.saved=false],
  ['无权',({context})=>context.authorized=false],
  ['旧修订',({context})=>context.base.revision='7'],
  ['错误计划',({context})=>context.analysis.plan.planFingerprint='old']
]){
  test(name+'不能发起试算',async({page})=>{
    const {calls,errors}=await open(page,{change});
    if(await button(page,'载入样本').isVisible())await button(page,'载入样本').click();
    await expect(button(page,'核对脚本')).toHaveCount(0);
    await expect(button(page,'运行隔离试算')).toHaveCount(0);
    expect(calls).toEqual([]);
    expect(errors).toEqual([]);
  });
}
