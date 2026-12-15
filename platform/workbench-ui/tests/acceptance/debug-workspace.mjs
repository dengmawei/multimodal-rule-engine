import {expect} from '@playwright/test';

/** 通过可见的工作台字段提交固定夹具。调用方控制设施与期望结果。 */
export async function openDebugEditor(page, config) {
  await page.goto(config.managementOrigin);
  await page.getByLabel('空间 ID').fill(config.spaceId);
  await page.getByLabel('测试访问凭据').fill(config.userToken);
  await page.getByRole('button',{name:'连接工作台',exact:true}).click();
  await page.getByRole('button',{name:'规则编排',exact:true}).click();
  await page.getByLabel('规则 ID',{exact:true}).fill(config.graphId);
  await page.getByRole('button',{name:'打开规则',exact:true}).click();
  await page.getByLabel('报告修订号').fill(config.graphRevision);
  await page.getByRole('button',{name:'查看契约报告',exact:true}).click();
  await page.getByRole('button',{name:/^(调试此修订|调试已保存节点)$/}).click();
}

export async function fillDebugFixture(page, fixture, node = null, boundary = null) {
  const editor = page.getByRole('form',{name:'调试输入'});
  await editor.getByLabel('执行范围').selectOption(node || '');
  if (boundary) {
    await editor.getByLabel('边界规则 ID').fill(boundary.boundaryGraphId);
    await editor.getByLabel('边界修订',{exact:true}).fill(boundary.boundaryRevision);
    await editor.getByRole('button',{name:'读取边界修订'}).click();
    for (const [label,key] of Object.entries({'样本来源节点':'sourceNodeId','来源输出端口':'sourcePort','选中节点输入端口':'inputPort',
      '选中节点输出端口':'outputPort','捕获目标节点':'sinkNodeId','捕获输入端口':'sinkPort'})) {
      await editor.getByLabel(label).selectOption(boundary[key]);
    }
  }
  await editor.getByLabel('来源分片（逗号分隔）').fill(fixture.partitions.join(','));
  await editor.getByLabel('范围起点（毫秒）').fill(String(fixture.rangeStartMillis));
  await editor.getByLabel('范围终点（毫秒）').fill(String(fixture.rangeEndMillis));
  if (fixture.initialClockMillis != null) await editor.getByLabel('初始处理时间（可选，毫秒）').fill(String(fixture.initialClockMillis));
  await editor.getByLabel('捕获明细上限').fill(String(fixture.resultLimit));
  for (const step of fixture.steps) {
    await editor.getByLabel('新增步骤类型').selectOption(step.kind);
    await editor.getByRole('button',{name:'添加步骤',exact:true}).click();
    const entry = editor.getByRole('listitem').last();
    await entry.getByLabel('步骤 ID',{exact:true}).fill(step.id);
    if (step.partition != null) await entry.getByLabel('所属分片').fill(step.partition);
    if (step.event != null) await entry.getByLabel('业务事件 JSON').fill(step.event);
    if (step.millis != null) await entry.getByLabel('步骤时间（毫秒）').fill(String(step.millis));
    if (step.afterData != null) await entry.getByLabel('关联样本步骤 ID').fill(step.afterData);
    if (step.mockArea != null) await entry.getByLabel('模拟区域值').fill(step.mockArea);
  }
  for (const assertion of fixture.expected) {
    await editor.getByRole('button',{name:'添加断言',exact:true}).click();
    const row = editor.locator('.debug-assert').last();
    for (const [name,key] of Object.entries({'记录类型':'recordKind','实体键':'entity','字段名':'field',
      '期望字段值（带类型 JSON）':'taggedValue','期望次数':'occurrences'})) {
      await row.getByLabel(name).fill(String(assertion[key]));
    }
  }
}

export async function debugResponse(page, button, path, method) {
  const response = page.waitForResponse(r => new URL(r.url()).pathname.includes(path) && r.request().method() === method,
    {timeout:120000});
  await page.getByRole('button',{name:button,exact:true}).click();
  const receipt = await response;
  const body = await receipt.json();
  const code = typeof body.code === 'string' && /^[A-Z0-9_]+$/.test(body.code) ? body.code : '';
  expect(receipt.status(),method+' '+new URL(receipt.url()).pathname+' '+code).toBe(200);
  return body;
}
