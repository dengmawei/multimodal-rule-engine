import {expect} from '@playwright/test';

/** 通过 Nginx 与正式工作台 API 读固定修订。第二个浏览器窗口只改本次创建的测试图。 */
export async function verifySavedContractReport(page, config) {
  const panel = page.getByRole('region', {name:'已保存修订的契约报告'});
  async function read(graph, revision, status = 200) {
    await panel.getByLabel('报告修订号').fill(revision);
    const path = '/graphs/' + graph + '/revisions/' + revision + '/contract-report';
    const response = page.waitForResponse(r => new URL(r.url()).pathname.endsWith(path));
    await panel.getByRole('button', {name:'查看契约报告'}).click();
    const received = await response;
    expect(received.status()).toBe(status);
    expect(received.headers()['cache-control']).toContain('no-store');
    return received.json();
  }
  const valid = await read(config.graphId, '1');
  await expect(panel.getByRole('status')).toContainText('契约通过');
  expect(valid.planEvidence).toBe('FROZEN_PLAN');
  expect(valid.bindings).toHaveLength(3);
  await expect(panel.getByText('冻结计划', {exact:false})).toContainText(valid.planFingerprint);

  await page.getByLabel('新规则名称').fill('契约报告历史修订');
  await page.getByRole('button', {name:'创建规则'}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 0');
  const graph = (await page.locator('.graph-heading .mono').allTextContents())[0]
    || await page.getByRole('heading', {name:'规则编排', exact:true}).locator('..').locator('.mono').innerText();
  const original = await read(graph, '0');
  expect(original.status).toBe('PARTIAL');
  expect(original.diagnostics.map(d => d.code)).toContain('GRAPH_EMPTY');

  const editor = await page.context().newPage();
  try {
    await editor.goto(config.managementOrigin);
    await editor.getByLabel('空间 ID').fill(config.spaceId);
    await editor.getByLabel('测试访问凭据').fill(config.userToken);
    await editor.getByRole('button', {name:'连接工作台', exact:true}).click();
    await editor.getByRole('button', {name:'规则编排', exact:true}).click();
    await editor.getByLabel('规则 ID', {exact:true}).fill(graph);
    await editor.getByRole('button', {name:'打开规则', exact:true}).click();
    await editor.getByLabel('规则名称', {exact:true}).fill('契约报告第二个修订');
    await editor.getByRole('button', {name:'保存草稿', exact:true}).click();
    await expect(editor.getByTestId('graph-revision')).toHaveText('修订 1', {timeout:60000});
  } finally {
    await editor.close();
  }
  expect(await read(graph, '0')).toEqual(original);
  const newer = await read(graph, '1');
  expect(newer.snapshotDigest).not.toBe(original.snapshotDigest);
  await read(graph, '2', 404);
  await expect(panel.getByRole('alert')).toContainText('未找到');
  await expect(panel.getByRole('status')).toHaveCount(0);
  return {graph, initial:original.snapshotDigest, updated:newer.snapshotDigest,
    validPlan:valid.planFingerprint, bindingCount:valid.bindings.length};
}
