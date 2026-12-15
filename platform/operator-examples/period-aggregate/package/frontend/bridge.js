const originInput = document.querySelector('#origin');
const inputMode = document.querySelector('#input-mode');
const apply = document.querySelector('#apply');
const validate = document.querySelector('#validate');
const status = document.querySelector('#status');
const keys = ['bridgeVersion', 'sessionId', 'pageInstanceId', 'nodeId', 'packageDigest'];
let binding, host, editRevision, contextRevision, config;
let canValidate = false;

function send(type, payload, requestId = crypto.randomUUID()) {
  parent.postMessage({ ...binding, type, requestId, editRevision, contextRevision, payload }, host);
}

function setReadOnly(readOnly) {
  originInput.disabled = readOnly;
  inputMode.disabled = readOnly;
  apply.disabled = readOnly;
  validate.disabled = !canValidate;
}

addEventListener('message', event => {
  if (event.source !== parent || (host && event.origin !== host)) return;
  const message = event.data;
  if (!message || typeof message !== 'object') return;
  if (!binding && message.type === 'INIT' && message.bridgeVersion === '1' && /^https?:\/\//.test(event.origin)) {
    host = event.origin;
    binding = Object.fromEntries(keys.map(key => [key, message[key]]));
    config = message.payload.config;
    editRevision = message.editRevision;
    contextRevision = message.contextRevision;
    originInput.value = config.windowOriginMillis ?? 0;
    inputMode.value = config.inputMode ?? 'BOUNDED';
    canValidate = message.payload.context.capabilities.includes('config.validate');
    setReadOnly(message.payload.context.readOnly);
    status.textContent = '配置已加载。';
    send('INIT_ACK', {}, message.requestId);
    return;
  }
  if (!binding || keys.some(key => message[key] !== binding[key])) return;
  if (message.type === 'GET_CONFIG') send('CONFIG_RESULT', { config }, message.requestId);
  if (message.type === 'CONTEXT_CHANGED') {
    contextRevision = message.contextRevision;
    setReadOnly(message.payload.readOnly);
  }
  if (message.type === 'CONFIG_ACCEPTED' && message.editRevision === editRevision) {
    status.textContent = '已暂存到工作台。';
  }
  if (message.type === 'RESPONSE' && message.editRevision === editRevision && message.contextRevision === contextRevision) {
    status.textContent = message.payload.ok ? '校验返回：' + message.payload.result.status : '校验未完成。';
  }
  if (message.type === 'DISPOSE') {
    setReadOnly(true);
    validate.disabled = true;
    send('DISPOSED', {}, message.requestId);
  }
});

apply.onclick = () => {
  const millis = originInput.valueAsNumber;
  if (!Number.isSafeInteger(millis)) {
    status.textContent = '请输入有效的整数毫秒。';
    return;
  }
  const next = { windowOriginMillis: millis };
  if (Object.hasOwn(config, 'inputMode') || inputMode.value !== 'BOUNDED') next.inputMode = inputMode.value;
  config = next;
  editRevision = String(BigInt(editRevision) + 1n);
  send('CONFIG_CHANGED', { config });
};
validate.onclick = () => send('REQUEST', { capability: 'config.validate', config });

// READY 只有公开能力清单。INIT 之后配置消息只发回已绑定的宿主来源。
parent.postMessage({
  type: 'READY', payload: { bridgeVersions: ['1'], requiredCapabilities: [], optionalCapabilities: ['config.validate'] }
}, '*');
