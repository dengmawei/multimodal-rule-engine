import {expect} from '@playwright/test';

// 服务端先提交原草稿。浏览器收到响应前，用户继续修改同一规则。
export async function editBeforeSaveResponse(page,{submittedTitle,localTitle,baseRevision,resultRevision}) {
  const routePattern='**/graphs/*/saves';
  const title=page.getByLabel('规则名称',{exact:true});
  const save=page.getByRole('button',{name:'保存草稿',exact:true});
  const gate=Promise.withResolvers();
  let arrived, calls=0;
  const holdResponse=async route=>{
    calls++;
    const response=await route.fetch({timeout:45000});
    try {
      arrived={status:response.status(),request:route.request().postDataJSON(),receipt:await response.json()};
      await gate.promise;
      await route.fulfill({response});
    } finally {
      await response.dispose();
    }
  };
  await page.route(routePattern,holdResponse);
  try {
    await title.fill(submittedTitle);
    await save.click();
    await expect.poll(()=>arrived?.status,{timeout:45000}).toBe(200);
    expect(arrived.request).toMatchObject({title:submittedTitle,expectedRevision:baseRevision});
    expect(arrived.receipt).toMatchObject({phase:'COMMITTED',resultRevision,saveId:arrived.request.saveId});
    await expect(page.getByTestId('graph-revision')).toHaveText('修订 '+baseRevision);
    await title.fill(localTitle);
    await expect(page.getByText('有未保存修改',{exact:true})).toBeVisible();
    await expect(save).toBeDisabled();

    gate.resolve();
    await expect(page.getByTestId('graph-revision')).toHaveText('修订 '+resultRevision);
    await expect(title).toHaveValue(localTitle);
    await expect(page.getByText('有未保存修改',{exact:true})).toBeVisible();
    await expect(page.getByText('上次分析对应较早的草稿，请重新预览。',{exact:true})).toBeVisible();
    await expect(save).toBeEnabled();
    expect(calls).toBe(1);
    return {saveId:arrived.receipt.saveId,baseRevision,resultRevision,submittedTitle,localTitle};
  } finally {
    gate.resolve();
    await page.unroute(routePattern,holdResponse);
  }
}
