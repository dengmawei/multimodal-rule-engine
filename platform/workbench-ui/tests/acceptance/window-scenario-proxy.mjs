import {expect} from '@playwright/test';
import {resolve} from 'node:path';

const sample=name=>resolve('../build-support/local-integration/pump-samples/v2/unit-temperature-'+name+'.json');
const configurations=graph=>Object.fromEntries(graph.nodes.map(n=>[n.nodeId,JSON.parse(n.configJson)]));

// 由公共代理夹具启动，全程使用同一图的控制器回执。浏览器示例只作口径对照。
export async function verifyWindow({page,origin,g,section,success,button,metric}){
  const panel=page.getByRole('region',{name:'同窗配置'});
  const endpoint=origin+g;
  const api=page.request;
  const writer={headers:{Authorization:'Bearer '+'x'.repeat(32)}};
  const reader={headers:{Authorization:'Bearer '+'r'.repeat(32)}};
  const preview=()=>page.waitForResponse(r=>r.url()===endpoint+'/plan-preview');
  const example=async(name,value)=>{
    await panel.locator('input[type=file]').setInputFiles(sample(name));
    await expect(panel.locator('output')).toHaveText(value);
  };
  const select=(name,label)=>panel.getByRole('combobox',{name,exact:true}).selectOption({label});
  const held=metric==='HELD';
  await expect(panel).toContainText('PARTIAL，仅预检');
  await button('配置窗口与同窗关联').click();
  await example('on-time','28 ℃');
  await select('每泵统计','按样本平均');
  await expect(panel.locator('output')).toHaveText('30 ℃');
  await select('每泵统计','按时长加权');
  await example('late-reading','26 ℃');
  await select('对照分支','等可信进度');
  await button('12 秒').click();
  await expect(panel).toContainText('等待可信进度覆盖窗尾');
  await button('13 秒').click();
  await expect(panel.locator('output')).toHaveText('28 ℃');
  await expect(button('应用窗口参数')).toBeDisabled();
  await button('返回画布').click();

  // 绕过面板从既有高级原文改坏关联窗口，服务和归档规划器都必须拦截。
  await page.locator('.graph-detail summary').filter({hasText:'高级设置'}).click();
  const editor=page.locator('.graph-detail textarea');
  const changed=JSON.parse(await editor.inputValue());
  changed.window.endMillis='20000';
  const rejected=preview();
  await editor.fill(JSON.stringify(changed));
  await editor.press('Tab');
  const invalid=await (await rejected).json();
  expect(invalid.analysis.status).toBe('INVALID');
  expect(invalid.scenario.status).toBe('BLOCKED');
  expect(invalid.analysis.diagnostics).toContainEqual(expect.objectContaining({
    nodeId:'equal',code:'WINDOW_MISMATCH',fieldPath:'/window'}));
  expect(invalid.analysis.diagnostics.some(d=>d.code==='WINDOW_INPUT_MISMATCH')).toBe(true);
  await expect(panel).toContainText('不能同窗关联');
  await button('定位 equal 输入').click();
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','equal');
  await button('撤销').click();
  await success();
  await expect(section).toContainText('编辑 3');
  if(held){
    await button('核对可信进度并应用完整策略').click();
    await expect(section).toContainText('编辑 4');
    await success();
    await expect(panel).toContainText('EVENT_TIME');
    await button('配置窗口与同窗关联').click();
    await panel.getByLabel('每泵最低覆盖').fill('75');
  }else{
    await button('配置窗口与同窗关联').click();
    await select('每泵统计','按样本平均');
    await select('参与门槛','按台数');
  }
  await panel.getByLabel('过程刷新').fill('5000');
  const candidate=preview();
  await button('应用窗口参数').click();
  const checked=await (await candidate).json();
  expect(checked.analysis.status).toBe('PARTIAL');
  expect(checked.analysis.plan).toBeNull();
  expect(checked.scenario.status).toBe('PRECHECKED');
  const sequence=held?5:4;
  await expect(section).toContainText('编辑 '+sequence);
  await success();
  const committed=page.waitForResponse(r=>r.url()===endpoint+'/saves');
  await button('保存草稿').click();
  const response=await committed;
  const submitted=response.request().postDataJSON();
  expect(response.status()).toBe(200);
  expect((await response.json()).resultRevision).toBe('2');
  await expect(section).toContainText('修订 2');
  await success();
  const saved=await (await api.get(endpoint+'/revisions/2',writer)).json();
  expect(saved.analysis.status).toBe('PARTIAL');
  expect(saved.analysis).not.toHaveProperty('scenarioTrialFingerprint');
  expect(JSON.parse(saved.graphJson)).toEqual(JSON.parse(submitted.graphJson));
  expect(JSON.parse(saved.editorStateJson)).toEqual(JSON.parse(submitted.editorStateJson));
  expect(JSON.parse(saved.editorStateJson).scenarioPlan.editSequence).toBe(sequence);
  const graph=JSON.parse(saved.graphJson);
  const {window,equal}=configurations(graph);
  expect(window.window.metric).toBe(metric);
  expect(window.policy).toBe(held?'STRICT':'TIMELY');
  expect(window.refreshMillis).toBe(5000);
  expect(window.coveragePercent).toBe(held?75:100);
  expect(equal).toEqual({...window,relation:'unit-members',minimumMembers:held?0:2,memberPercent:held?100:0});
  expect(graph.edges).toHaveLength(1);
  expect(graph.terminals).toEqual([]);
  expect(saved.graphJson).not.toContain('readings');
  await page.locator('[data-node-id="window"] .graph-node-handle').click();
  await button('配置窗口与同窗关联').click();
  await example('on-time',held?'28 ℃':'30 ℃');
  await example('late-reading',held?'28 ℃':'30 ℃');
  const dialog=page.getByRole('dialog',{name:'窗口统计与关联参数'});
  async function capture(name){
    if(process.env.WINDOW_PROXY_EVIDENCE)
      await dialog.screenshot({path:resolve(process.env.WINDOW_PROXY_EVIDENCE,name+'.png')});
  }
  await capture(metric);
  if(held){
    await select('对照分支','按截止已收');
    await expect(panel.locator('output')).toHaveText('26 ℃');
    await capture('timely');
    await page.setViewportSize({width:390,height:844});
    expect(await dialog.evaluate(d=>d.scrollWidth<=d.clientWidth)).toBe(true);
    await capture('mobile');
  }
  await button('返回画布').click();
  await expect(button('运行此修订')).toHaveCount(0);
  await expect(button('调试规则')).toHaveCount(0);
  const previous=await api.get(endpoint+'/revisions/1',reader);
  expect(previous.status()).toBe(200);
  expect(JSON.parse((await previous.json()).graphJson).nodes).toHaveLength(0);
  for(const action of ['/saves','/plan-preview']){
    const denied=await api.post(endpoint+action,{...reader,data:submitted});
    expect(denied.status()).toBe(403);
    expect((await denied.json()).code).toBe('GRAPH_WRITE_FORBIDDEN');
  }
  const stale=await api.post(endpoint+'/plan-preview',{...writer,data:submitted});
  expect(stale.status()).toBe(409);
  expect((await stale.json()).code).toBe('GRAPH_REVISION_CONFLICT');
  const trial=await api.get(endpoint+'/revisions/2/isolated-trial-plan',writer);
  expect(trial.status()).toBe(409);
  expect((await trial.json()).code).toBe('GRAPH_PLAN_NOT_VALID');
  console.log('PASS WINDOW',metric,page.context().browser().version(),'R2',sequence,checked.scenario.fingerprint,
    'PARTIAL',window.policy,'WINDOW_MISMATCH equal /window, 403 write, 409 stale, 409 trial');
}
