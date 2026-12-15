import test from 'node:test';
import assert from 'node:assert/strict';
import { configurePluginFrame, listenToPluginFrame } from '../../src/preview/frame-policy.js';

function frame() {
  return { attributes: {}, contentWindow: {}, setAttribute(name, value) { this.attributes[name] = value; } };
}
const options = { managementOrigin: 'http://localhost:8100', pluginOrigin: 'http://127.0.0.1:8101',
  resourceUrl: `http://127.0.0.1:8101/plugin/t06/space/grant/${'A'.repeat(43)}/frontend/index.html` };
test('only explicitly separated resource origin gets a bounded sandbox', () => {
  const target = frame(); configurePluginFrame(target, options);
  assert.equal(target.attributes.sandbox, 'allow-scripts allow-same-origin');
  assert.equal(target.referrerPolicy, 'no-referrer');
  assert.equal(target.src, options.resourceUrl);
  for (const overrides of [
    { pluginOrigin: 'http://localhost:8101' },
    { resourceUrl: 'https://external.example/index.html' },
    { resourceUrl: options.resourceUrl + '?admin=secret' },
    { resourceUrl: 'javascript:alert(1)' },
    { pluginOrigin: 'http://user:password@127.0.0.1:8101' },
  ]) assert.throws(() => configurePluginFrame(frame(), { ...options, ...overrides }));
});
test('origin AND source are required and disposed listeners reject late events', () => {
  const target=frame(), accepted=[]; let listener;
  const host={ addEventListener(type, callback) { listener=callback; }, removeEventListener(type, callback) { assert.equal(callback, listener); } };
  const stop=listenToPluginFrame(host,target,options.pluginOrigin,event=>accepted.push(event.data));
  listener({ origin: options.pluginOrigin, source: {}, data: 'other iframe' });
  listener({ origin: options.managementOrigin, source: target.contentWindow, data: 'wrong origin' });
  listener({ origin: options.pluginOrigin, source: target.contentWindow, data: 'accepted' });
  stop(); listener({ origin: options.pluginOrigin, source: target.contentWindow, data: 'late' });
  assert.deepEqual(accepted,['accepted']);
});
