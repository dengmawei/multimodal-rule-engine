import {expect} from '@playwright/test';
import {mkdir} from 'node:fs/promises';

export const button = (page,name) => page.getByRole('button',{name,exact:true});
const field = (page,name) => page.getByLabel(name,{exact:true});
const dialog = page => page.getByRole('dialog');
export async function capture(page,name) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  const folder = process.env.ASSET_EVIDENCE;
  if (!folder) return;
  await mkdir(folder,{recursive:true});
  const mobile = page.viewportSize().width <= 660;
  if (mobile && name.startsWith('compare')) await page.evaluate(() => window.scrollTo(0,document.body.scrollHeight));
  await page.screenshot({path:folder+'/'+name+'.png',animations:'disabled',fullPage:!mobile});
}

async function point(page,id,name,code) {
  const box = dialog(page);
  await field(box,'测点 ID').fill(id);
  await field(box,'测点名称').fill(name);
  await field(box,'点码').fill(code);
  await field(box,'单位').fill('℃');
}
async function save(page,title='保存') {
  await button(dialog(page),title).click();
  await expect(dialog(page)).toHaveCount(0);
  await expect(page.locator('.asset-panel>.notice')).toContainText('已保存');
}
export async function definitions(page, includeThird=true) {
  await button(page,'模板').click();
  await button(page,'新建模板').click();
  const box = dialog(page);
  await field(box,'模板 ID').fill('pump');
  await field(box,'名称').fill('循环泵');
  await point(page,'pump.driveTemperature','驱动端温度','de');
  await save(page);
  await capture(page,'template');
  await button(page,'实例').click();
  for (const i of includeThird?[1,2,3]:[1,2]) {
    await button(page,'新建实例').click();
    await field(box,'实例 ID').fill('P10'+i);
    await field(box,'名称').fill('循环泵 '+i);
    await box.getByLabel(/业务点 ID/).fill('bp10'+i+'de');
    await save(page);
    await expect(page.locator('.detail')).toContainText('驱动端温度');
  }
  if (!includeThird) return;
  await button(page,'扩展业务点').click();
  await point(page,'bp103nde','非驱动端温度','de');
  await button(box,'保存').click();
  await expect(box.getByRole('alert')).toContainText('不能覆盖');
  await field(box,'点码').fill('nde');
  await save(page);
  await capture(page,'instance');
  await page.getByRole('button',{name:/P101/}).click();
  await expect(page.locator('.detail')).not.toContainText('非驱动端');
}
export async function confirmBinding(page,i) {
  const box = dialog(page);
  await expect(box).toContainText('cp'+i+'de → bp10'+i+'de');
  await expect(button(box,'确认绑定')).toBeDisabled();
  await box.getByRole('checkbox').check();
  await save(page,'确认绑定');
}
export async function fromDirectory(page,i,suffix) {
  const chosen = page.getByRole('button',{name:new RegExp('cp'+i+'de')});
  await field(page,'筛选采集点').fill('D'+i);
  await chosen.click();
  await button(page,'进入绑定').click();
  await field(page,'筛选实例').fill('P10'+i);
  await page.getByRole('button',{name:new RegExp('P10'+i)}).click();
  await button(page,'绑定').click();
  if (suffix) await capture(page,'confirm-'+suffix);
  await confirmBinding(page,i);
  await expect(page.locator('.detail')).toContainText('D'+i+' / properties.de');
  await button(page,'返回采集目录').click();
  await expect(chosen).toHaveAttribute('aria-pressed','true');
  await expect(field(page,'筛选采集点')).toHaveValue('D'+i);
  if (suffix) await capture(page,'return-'+suffix);
}
export async function group(page, includeThird=true) {
  await button(page,'机组').click();
  await button(page,'新建机组').click();
  const box = dialog(page);
  await field(box,'机组 ID').fill('G1');
  for (const i of [1,2]) await box.getByLabel(new RegExp('P10'+i)).check();
  await save(page,'保存完整清单');
  await button(page,'冻结新快照').click();
  await field(box,'快照修订').fill('1');
  await save(page,'确认冻结');
  if (!includeThird) return;
  await button(page,'编辑成员').click();
  await box.getByLabel(/P103/).check();
  await save(page,'保存完整清单');
  await page.getByLabel('对比历史快照').selectOption('1');
  await expect(page.locator('.history')).toContainText('新增 P103');
  await expect(page.locator('.history')).toContainText('缺绑');
  await expect(button(page,'冻结新快照')).toBeDisabled();
  await capture(page,'candidate');
  await button(page,'补绑 P103').click();
  await field(box,'流 ID').fill('pump-temperature');
  await field(box,'流修订').fill('1');
  await field(box,'解析修订').fill('3');
  await button(box,'查询').click();
  await box.getByRole('button',{name:/cp3nde/}).click();
  await expect(box.getByRole('alert')).toContainText('用途不符');
  await expect(button(box,'确认绑定')).toBeDisabled();
  await capture(page,'refused');
  await box.getByRole('button',{name:/cp3de/}).click();
  await confirmBinding(page,3);
  await expect(page.locator('.history')).toContainText('P101、P102（2 个成员）');
  await expect(page.locator('.history')).toContainText('已绑定');
  await capture(page,'repaired');
}
