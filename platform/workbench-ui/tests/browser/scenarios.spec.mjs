import {test,expect} from '@playwright/test';
import {sample,spaceId,startReview,templateId,token} from '../acceptance/scenario-review.mjs';
const evidence=process.env.SCENARIO_EVIDENCE;
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const capture=async(page,name)=>{
  if(evidence)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
};
let server,origin;
const state=sample();
test.beforeAll(async()=>{({server,origin}=await startReview(state));});
test.afterAll(async()=>{await server?.close();});
test.use({viewport:{width:1440,height:900}});

async function login(page,options={}){
  Object.assign(state,sample(options));
  await page.goto(origin+'?view=graph&space='+spaceId);
  await page.locator('#credential').fill(token);
  await button(page,'连接工作台').click();
  await button(page,'场景模板').click();
  return state;
}
async function selectHistory(page){
  await page.getByRole('button',{name:/pump\.temperature\.mean/}).click();
  await expect(page.getByText('默认 30 000 ms')).toBeVisible();
  await page.getByLabel('模板修订').selectOption('1');
  await expect(page.getByText('默认 15 000 ms')).toBeVisible();
}
async function submit(page){
  await page.getByLabel('独立规则名称').fill('循环水一号泵组均温');
  await button(page,'生成独立草稿').click();
}

test('历史修订生成独立图，另存只带已保存的来源，编辑不改原规则和模板',async({page})=>{
  const state=await login(page);
  await selectHistory(page);
  await page.getByLabel('独立规则名称').fill('循环水一号泵组均温');
  await capture(page,'revision');
  await button(page,'生成独立草稿').click();
  await button(page,'打开独立草稿').click();
  await expect(page.getByRole('heading',{name:'循环水一号泵组均温'})).toBeVisible();
  await expect(page.getByTestId('graph-edge')).toHaveCount(2);
  await expect(page.locator('.graph-origin')).toContainText('pump.temperature.mean · 修订 1');
  await expect(button(page,'业务配置视图')).toHaveAttribute('aria-pressed','true');
  for(const name of ['编排画布','隔离试算','结果输出','发布与启动','业务配置']){
    await button(page,name+'视图').click();
    await expect(button(page,name+'视图')).toHaveAttribute('aria-pressed','true');
    await expect(page.getByTestId('graph-revision')).toHaveText('修订 0');
  }
  expect(state.posts).toEqual([{templateId,templateRevision:'1',title:'循环水一号泵组均温',requestId:expect.any(String)}]);
  await capture(page,'draft');
  await page.getByLabel('规则名称',{exact:true}).fill('一号泵组调整版');
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  await button(page,'另存为独立规则').click();
  await page.getByLabel('独立规则名称').fill('二号泵组');
  await button(page,'确认另存').click();
  await button(page,'打开独立草稿').click();
  await expect(page.getByRole('heading',{name:'二号泵组'})).toBeVisible();
  expect(state.posts[1]).toEqual({templateId,templateRevision:'1',title:'二号泵组',requestId:expect.any(String),
    copyFrom:{graphId:'draft-1',revision:'1'}});
  await page.getByLabel('规则名称',{exact:true}).fill('本地调整');
  await expect(button(page,'另存为独立规则')).toBeDisabled();
  await button(page,'pump.temperature.mean · 修订 1').click();
  await expect(page.getByText(/请先回画布/)).toBeVisible();
  await expect(page.getByText('默认 15 000 ms')).toBeVisible();
  await button(page,'编排画布').click();
  await expect(page.getByRole('heading',{name:'本地调整'})).toBeVisible();
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  expect(state.graphs.get('draft-1').title).toBe('一号泵组调整版');
  expect(state.graphs.get('draft-2').title).toBe('本地调整');
  expect(JSON.parse(state.graphs.get('draft-2').graphJson).nodes[1].configJson).toBe('{"validForMillis":15000}');
});

test('套用瞬间停用，刷新历史仍可读，不按同名模板替换',async({page})=>{
  const state=await login(page);
  await selectHistory(page);
  state.phase='DISABLED';
  await submit(page);
  await expect(page.getByText(/模板已停用。所有修订/)).toBeVisible();
  await button(page,'关闭回执').click();
  await expect(page.getByLabel('模板修订')).toHaveValue('1');
  await expect(button(page,'生成独立草稿')).toHaveCount(0);
  await capture(page,'disabled');
  await page.getByLabel('模板修订').selectOption('2');
  await expect(page.getByText('默认 30 000 ms')).toBeVisible();
  expect(state.graphs.size).toBe(0);
  state.phase='ACTIVE';
  await button(page,'刷新目录').click();
  await expect(button(page,'生成独立草稿')).toBeDisabled();
  await page.getByRole('button',{name:/pump\.temperature\.legacy/}).click();
  await expect(button(page,'生成独立草稿')).toHaveCount(0);
});

test('丢回执跨页查证，错版回执和错源图不能打开，恢复仅一次写入',async({page})=>{
  const state=await login(page,{lost:true,mismatch:true,wrongSource:true});
  await selectHistory(page);
  await submit(page);
  await expect(button(page,'查证原请求')).toBeVisible();
  await button(page,'编排画布').click();
  await button(page,'场景模板').click();
  await button(page,'查证原请求').click();
  await expect(button(page,'查证原请求')).toBeVisible();
  await capture(page,'unknown');
  state.mismatch=false;
  await button(page,'查证原请求').click();
  await button(page,'打开独立草稿').click();
  await expect(page.getByText(/无法核对草稿权限/)).toBeVisible();
  state.wrongSource=false;
  await button(page,'打开独立草稿').click();
  await expect(page.getByRole('heading',{name:'循环水一号泵组均温'})).toBeVisible();
  expect(state.posts).toHaveLength(1);
  expect(state.queries).toEqual(Array(2).fill(state.posts[0].requestId));
});

test('窄屏只读、断流重试和撤权清屏',async({page})=>{
  await page.setViewportSize({width:375,height:800});
  const state=await login(page,{write:false,status:503});
  await expect(page.getByText(/读取失败，当前状态未知/)).toBeVisible();
  state.status=200;
  await button(page,'重试读取').click();
  await selectHistory(page);
  await expect(page.getByText('当前账户仅可查阅模板。')).toBeVisible();
  await expect(button(page,'生成独立草稿')).toHaveCount(0);
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
  state.status=403;
  await button(page,'刷新目录').click();
  await expect(page.getByText(/无权读取/)).toBeVisible();
  await expect(page.getByText('默认 15 000 ms')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
});

test('目录接口未部署时提示核对服务，不能回退样本或空目录',async({page})=>{
  const state=await login(page,{status:404});
  await expect(page.getByText(/未找到场景模板目录接口/)).toBeVisible();
  await expect(page.getByText('此空间暂无场景模板。')).toHaveCount(0);
  await expect(button(page,'生成独立草稿')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
});

test('写权限被服务拒绝不能报成功',async({page})=>{
  const state=await login(page,{forbidden:true});
  await selectHistory(page);
  await submit(page);
  await expect(page.getByText(/当前账户无权创建草稿/)).toBeVisible();
  await expect(button(page,'打开独立草稿')).toHaveCount(0);
  expect(state.graphs.size).toBe(0);
});

test('只在选定修订覆盖开放参数，越界不发请求，另存剥离原图现场信息',async({page})=>{
  await login(page);
  await selectHistory(page);
  await expect(button(page,'停用模板')).toHaveCount(0);
  const check=page.getByLabel('覆盖读数有效期');
  const value=page.getByLabel('读数有效期覆盖值');
  await check.check();
  await value.fill('60001');
  await page.getByLabel('独立规则名称').fill('泵组有效期覆盖');
  await expect(page.getByText('请输入 1000 至 60000 的整数。')).toBeVisible();
  await expect(button(page,'生成独立草稿')).toBeDisabled();
  expect(state.posts).toHaveLength(0);
  await page.getByLabel('模板修订').selectOption('2');
  await expect(check).not.toBeChecked();
  await check.check();
  await expect(value).toHaveValue('30000');
  await value.fill('20000');
  await page.getByLabel('独立规则名称').fill('泵组有效期覆盖');
  await capture(page,'override');
  await button(page,'生成独立草稿').click();
  await button(page,'打开独立草稿').click();
  await expect(button(page,'另存为模板草稿')).toBeDisabled();
  expect(state.posts[0].overrides).toEqual([{id:'validForMillis',value:'20000'}]);
  const original=state.graphs.get('draft-1');
  const raw=JSON.parse(original.graphJson);
  expect(JSON.parse(raw.nodes[1].configJson)).toEqual({validForMillis:20000});
  raw.nodes[1].configJson=JSON.stringify({validForMillis:20000,grant:'fixture-only',snapshot:'old'});
  original.graphJson=JSON.stringify(raw);
  original.editorStateJson='{"runtime":"fixture-only"}';
  await button(page,'另存为独立规则').click();
  await expect(check).toHaveCount(0);
  await page.getByLabel('独立规则名称').fill('另一机组');
  await button(page,'确认另存').click();
  await button(page,'打开独立草稿').click();
  await expect(page.getByRole('heading',{name:'另一机组'})).toBeVisible();
  const copy=state.graphs.get('draft-2');
  expect(JSON.parse(JSON.parse(copy.graphJson).nodes[1].configJson)).toEqual({validForMillis:20000});
  expect(copy.editorStateJson).toBe('{}');
  expect(original.graphJson).toContain('fixture-only');
  expect(state.posts[1].overrides).toBeUndefined();
});

test('历史页主动停用按当前修订确认，超时查原请求，全修订禁止套用',async({page})=>{
  await login(page,{canDisable:true,lost:true});
  await selectHistory(page);
  await button(page,'停用模板').click();
  await button(page,'取消').click();
  expect(state.disables).toHaveLength(0);
  await button(page,'停用模板').click();
  await button(page,'确认停用全部修订').click();
  await expect(page.getByText(/停用结果尚未确认/)).toBeVisible();
  await button(page,'查证原请求').click();
  await expect(page.getByText(/模板已停用。所有修订/)).toBeVisible();
  await expect(page.getByLabel('模板修订')).toHaveValue('1');
  await capture(page,'disable-receipt');
  await button(page,'关闭回执').click();
  await page.getByLabel('模板修订').selectOption('2');
  await expect(button(page,'生成独立草稿')).toHaveCount(0);
  expect(state.disables).toEqual([{currentRevision:'2',requestId:expect.any(String)}]);
  expect(state.posts).toHaveLength(0);
});

test('另存模板要求同版整图隔离试算，缺接口或覆盖不足阻断，错报告回执只查证',async({page})=>{
  await login(page,{valid:true,reviewStatus:404});
  await selectHistory(page);
  await submit(page);
  await button(page,'打开独立草稿').click();
  const open=button(page,'另存为模板草稿');
  const close=page.getByRole('dialog').getByRole('button',{name:'关闭',exact:true});
  await open.click();
  await expect(page.getByText(/未找到另存审阅接口/)).toBeVisible();
  await close.click();
  state.reviewStatus=200;
  state.trial={coverage:'PARTIAL'};
  await open.click();
  await expect(page.getByText(/试算未覆盖整图/)).toBeVisible();
  await expect(button(page,'确认另存模板草稿')).toHaveCount(0);
  expect(state.templates).toHaveLength(0);
  await close.click();
  state.trial={};
  await open.click();
  await page.getByLabel('模板名称').fill('泵组均温 · 通用');
  await capture(page,'template-review');
  state.lost=true;
  state.mismatch=true;
  await button(page,'确认另存模板草稿').click();
  await expect(button(page,'查证原请求')).toBeVisible();
  await close.click();
  await button(page,'查看模板另存回执').click();
  await button(page,'查证原请求').click();
  await expect(button(page,'查证原请求')).toBeVisible();
  state.mismatch=false;
  await button(page,'查证原请求').click();
  await expect(page.getByText(/已生成模板草稿 review.mean · R0，尚未发布/)).toBeVisible();
  expect(state.templates).toEqual([{graphId:'draft-1',graphRevision:'0',requestId:expect.any(String),
    reviewId:'review-1',reportId:'report-1',planFingerprint:'sha256:'+'a'.repeat(64),name:'泵组均温 · 通用'}]);
  expect(state.graphs.size).toBe(1);
  await button(page,'关闭回执').click();
  await page.getByLabel('规则名称',{exact:true}).fill('试算之后的本地变更');
  await expect(open).toBeDisabled();
});
