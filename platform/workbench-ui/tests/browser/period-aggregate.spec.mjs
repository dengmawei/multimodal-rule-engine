import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';

const packageFiles = new URL('../../../operator-examples/period-aggregate/package/frontend/', import.meta.url);
const previewFiles = new URL('../../src/preview/', import.meta.url);

function listen(handler) {
  const server = createServer(handler);
  return new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve(server)));
}

async function file(response, location, type) {
  response.writeHead(200, { 'Content-Type': type, 'Cache-Control': 'no-store' });
  response.end(await readFile(location));
}

test('随包页面通过专用来源编辑原点并交回宿主暂存', async ({ page }) => {
  let managementOrigin;
  const plugin = await listen(async (request, response) => {
    const name = request.url?.split('/').at(-1);
    if (!['index.html', 'bridge.js'].includes(name)) { response.writeHead(404).end(); return; }
    response.setHeader('Content-Security-Policy', "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; frame-ancestors " + managementOrigin);
    await file(response, new URL(name, packageFiles), name.endsWith('.js') ? 'application/javascript' : 'text/html; charset=utf-8');
  });
  const pluginOrigin = 'http://127.0.0.1:' + plugin.address().port;
  const management = await listen(async (request, response) => {
    const name = request.url?.slice(1);
    if (['preview-bridge.js', 'frame-policy.js', 'wire-values.js'].includes(name)) {
      await file(response, new URL(name, previewFiles), 'application/javascript');
      return;
    }
    response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    response.end(`<!doctype html><body><p id="state"></p><script type="module">
      import { PreviewBridge } from '/preview-bridge.js';
      import { configurePluginFrame, installHostFramePolicy, listenToPluginFrame } from '/frame-policy.js';
      const pluginOrigin = ${JSON.stringify(pluginOrigin)};
      installHostFramePolicy(document, pluginOrigin);
      const frame = document.createElement('iframe');
      configurePluginFrame(frame, { managementOrigin: location.origin, pluginOrigin,
        resourceUrl: pluginOrigin + '/plugin/t06/period/index.html' });
      const bridge = new PreviewBridge({
        binding: { sessionId: 'session', pageInstanceId: 'page', nodeId: 'node', spaceId: 'space',
          packageDigest: 'sha256:' + '1'.repeat(64) },
        initialConfig: {}, requestedCapabilities: ['config.validate'], supportedCapabilities: ['config.validate'],
        validate: ({ config }) => ({ status: Number.isSafeInteger(config.windowOriginMillis) ? 'VALID' : 'INVALID' }),
        send: message => frame.contentWindow.postMessage(message, pluginOrigin),
        onState: state => document.querySelector('#state').textContent = state
      });
      listenToPluginFrame(window, frame, pluginOrigin, event => bridge.receive(event.data));
      window.preview = bridge;
      document.body.append(frame);
      </script>`);
  });
  managementOrigin = 'http://localhost:' + management.address().port;
  try {
    await page.goto(managementOrigin);
    await expect(page.locator('#state')).toHaveText('ACTIVE');
    const editor = page.frameLocator('iframe');
    const origin = editor.getByRole('spinbutton', { name: '窗口原点（毫秒）' });
    await expect(origin).toHaveValue('0');
    await origin.fill('1250');
    await editor.getByRole('button', { name: '应用到当前配置' }).click();
    await expect(editor.locator('#status')).toHaveText('已暂存到工作台。');
    const result = await page.evaluate(() => window.preview.getConfig());
    expect(result.config.windowOriginMillis).toBe(1250);
    await editor.getByRole('button', { name: '校验' }).click();
    await expect(editor.locator('#status')).toHaveText('校验返回：VALID');
    await page.evaluate(() => window.preview.setReadOnly(true));
    await expect(origin).toBeDisabled();
  } finally {
    await page.close();
    await Promise.all([management, plugin].map(server => new Promise(resolve => server.close(resolve))));
  }
});
