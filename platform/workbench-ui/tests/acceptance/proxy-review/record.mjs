import {join} from 'node:path';

// 多个身份各有独立上下文。先关闭上下文冲刷最后一帧，再按业务动作命名。
const captures = new Map();
export async function reviewPage(browser, name, options) {
  const dir = process.env.PROXY_REVIEW_VIDEO;
  if (!dir) return browser.newPage(options);
  const page = await browser.newPage({...options,recordVideo:{dir,size:options.viewport}});
  captures.set(page, join(dir,name+'.webm'));
  return page;
}

export async function finishReview(browser) {
  try {
    for (const [page,file] of captures) {
      await page.context().close();
      await page.video().saveAs(file);
      await page.video().delete();
    }
  } finally {
    captures.clear();
    await browser.close();
  }
}
