import {expect} from '@playwright/test';
import {button,capture} from './asset-flow.mjs';
import {fileURLToPath} from 'node:url';

export async function bindingReview(page, workbook, suffix) {
  const box = page.getByRole('dialog');
  await button(page,'业务绑定 Excel').click();
  const file = box.locator('input[type=file]');
  await file.setInputFiles(fileURLToPath(new URL('../../../contract-json/src/test/resources/source-catalog/v1/local/catalog.xlsx',import.meta.url)));
  await expect(box.getByRole('alert')).toContainText('外部目录 Excel，请先转换为 JSONL');
  await file.setInputFiles(workbook);
  await expect(box.getByRole('checkbox')).toHaveCount(5);
  await expect(button(box,'确认绑定所选项')).toBeDisabled();
  for (const n of [2,3,4]) await box.getByLabel('选择第 '+n+' 行').check();
  await expect(box).toContainText('已选 3 / 5');
  await capture(page,'preview-'+suffix);
  await button(box,'确认绑定所选项').click();
  await expect(page.locator('.asset-panel>.notice')).toContainText('已回读确认 3 项绑定');
  await button(page,'业务绑定 Excel').click();
  await file.setInputFiles(workbook);
  await expect(box.getByText('无变化',{exact:true})).toHaveCount(3);
  await expect(box.getByRole('checkbox',{disabled:true})).toHaveCount(3);
  await button(box,'取消').click();
  await button(page,'定位业务点').click();
  await box.getByLabel('筛选业务点').fill('D061');
  await expect(box.locator('.object-choice')).toHaveCount(2);
  await box.getByRole('button',{name:/D061.outlet/}).click();
  await expect(page.locator('.asset-panel>.notice')).toContainText('D061.outlet → P061.outlet · 绑定修订 1');
  await expect(page.locator('.detail')).toContainText('实例 P061');
  await capture(page,'located-'+suffix);
}
