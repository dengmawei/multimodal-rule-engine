import {expect} from '@playwright/test';
import {mkdir,writeFile} from 'node:fs/promises';

const box=page=>page.getByRole('region',{name:'持续告警与事件计数'});
const configs=graph=>Object.fromEntries(graph.nodes.map(n=>[n.nodeId,JSON.parse(n.configJson)]));
const headers={Authorization:'Bearer '+'x'.repeat(32)};

// 从真实工作台场景表单生成的原图开始。只经界面改图，额外请求仅验证访问边界。
export async function editAlarm(page,section,url,sample,folder){
  await mkdir(folder,{recursive:true});
  const preview=()=>page.waitForResponse(r=>r.url()===url+'/plan-preview'&&r.request().method()==='POST',{timeout:20000});
  const denied=await page.request.post(url+'/scenario-forms',{headers,
    data:{...sample,selection:{...sample.selection,groupId:'not-visible'}}});
  expect(denied.status()).toBe(403);
  expect((await denied.json()).code).toBe('GROUP_NOT_VISIBLE');
  const settings=box(page);
  await page.locator('[data-node-id="sustained-alarm"] .graph-node-handle').click();
  await expect(settings).toContainText('触发 110 秒，恢复 200 秒');
  await expect(settings).toContainText('MISSING_OBJECT');
  const broken=preview();
  await page.getByTestId('graph-edge').first().getByRole('button',{name:'删除连线'}).click();
  const failure=await (await broken).json();
  expect(failure.analysis.status).toBe('INVALID');
  expect(failure.analysis.diagnostics).toContainEqual(expect.objectContaining({
    code:'SCENARIO_EDGE_MISSING',nodeId:'sustained-alarm',portId:'in',fieldPath:'/ports/in'
  }));
  await settings.getByRole('button',{name:/定位 sustained-alarm .*SCENARIO_EDGE_MISSING/}).click();
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','sustained-alarm');
  const fixed=preview();
  await settings.getByRole('button',{name:'恢复 condition.out → sustained-alarm.in'}).click();
  expect((await (await fixed).json()).scenario.status).toBe('PRECHECKED');
  await expect(section).toContainText('编辑 3');
  // 仅篡改预检副本的来源版本，不能把不一致的告警映射当作可执行图。
  const input=(await fixed).request().postDataJSON();
  const graph=JSON.parse(input.graphJson);
  const mapping=graph.nodes.find(n=>n.nodeId==='mapping');
  mapping.configJson=JSON.stringify({...JSON.parse(mapping.configJson),definitionVersion:'wrong'});
  const mismatch=await page.request.post(url+'/plan-preview',{headers,
    data:{...input,saveId:'mapping-version-mismatch',graphJson:JSON.stringify(graph)}});
  expect(mismatch.status()).toBe(200);
  const rejected=await mismatch.json();
  expect(rejected.scenario.status).toBe('BLOCKED');
  expect(rejected.analysis.diagnostics).toContainEqual(expect.objectContaining({
    code:'SCENARIO_PARAMETER_MISMATCH',nodeId:'mapping',fieldPath:'/definitionVersion'
  }));
  const apply=async(trigger,recovery,condition,version)=>{
    await settings.getByLabel('触发持续时间').fill(trigger);
    await settings.getByLabel('恢复持续时间').fill(recovery);
    await settings.getByLabel('恢复依据').selectOption(condition);
    await expect(settings.getByRole('alert')).toContainText('填写新的定义版本');
    await settings.getByLabel('告警定义版本').fill(version);
    await settings.getByLabel('窗尾去重保留').fill('7200000');
    await settings.getByLabel('对象去重范围').selectOption('TRIGGERED,RECOVERED');
    const checked=preview();
    await settings.getByRole('button',{name:'应用告警与计数并预检'}).click();
    const response=await checked;
    const candidate=await response.json();
    expect(candidate.scenario.status).toBe('PRECHECKED');
    expect(candidate.analysis.status).toBe('PARTIAL');
    expect(candidate.analysis.plan).toBeNull();
    await expect(section).toContainText('编辑 '+candidate.scenario.editSequence);
    await expect(section).toContainText('预检通过',{timeout:15000});
    return configs(JSON.parse(response.request().postDataJSON().graphJson));
  };
  const zero=await apply('0','0','','2');
  expect(zero['sustained-alarm']).toMatchObject({triggerSeconds:0,recoverySeconds:0,definitionVersion:'2'});
  expect(zero['sustained-alarm']).not.toHaveProperty('recovery');
  expect(zero.mapping.definitionVersion).toBe('2');
  await expect(settings).toContainText('触发 0 秒，恢复 120 秒');
  await apply('60','30','cool','3');
  await expect(settings).toContainText('触发 110 秒，恢复 200 秒');
  await expect(section).toContainText('编辑 5');
  await writeFile(folder+'/checks.json',JSON.stringify({denied:denied.status(),mappingMismatch:rejected.analysis.diagnostics,
    diagnostics:failure.analysis.diagnostics,zero},null,2)+'\n');
}

export async function checkAlarm(page,params,graph,saved,folder,chrome){
  expect(params['sustained-alarm']).toMatchObject({triggerSeconds:60,recoverySeconds:30,recovery:'cool',definitionVersion:'3'});
  expect(params.mapping).toEqual({sourceNodeId:'sustained-alarm',definitionId:'high-temperature',
    definitionVersion:'3',ruleVersion:'1',policy:'STRICT'});
  expect(params.count.retentionMillis).toBe(7200000);
  expect(params.count.items[2].actions).toEqual(['TRIGGERED','RECOVERED']);
  expect(params.count.items.map(i=>i.method)).toEqual(['COUNT','COUNT','DISTINCT','COUNT']);
  expect(graph.edges.map(e=>e.from.nodeId+'.'+e.from.portId+'>'+e.to.nodeId+'.'+e.to.portId).sort()).toEqual([
    'condition.out>sustained-alarm.in','mapping.out>count.in','sustained-alarm.out>mapping.in']);
  await expect(box(page).getByLabel('告警定义版本')).toHaveValue('3');
  await expect(box(page).getByLabel('窗尾去重保留')).toHaveValue('7200000');
  await expect(page.getByRole('button',{name:'运行此修订'})).toHaveCount(0);
  // 侧栏独立滚动，切到窄屏的整行布局并留足高度，避免截图被上方工具栏裁切。
  await page.setViewportSize({width:1000,height:2800});
  await box(page).scrollIntoViewIfNeeded();
  await box(page).screenshot({path:folder+'/panel.png',animations:'disabled'});
  await writeFile(folder+'/revision.json',JSON.stringify({chrome,revision:saved.revision,
    graph,editor:JSON.parse(saved.editorStateJson),status:saved.analysis.status,diagnostics:saved.analysis.diagnostics},null,2)+'\n');
}
