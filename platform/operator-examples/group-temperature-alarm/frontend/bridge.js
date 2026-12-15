const form = document.querySelector('form');
const inputs = Array.from(form.querySelectorAll('input'));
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
  inputs.forEach(input => { input.disabled = readOnly; });
  if (apply) apply.disabled = readOnly;
  validate.disabled = !canValidate;
}

function applyConfig() {
  if (!binding || (apply && apply.disabled) || !form.reportValidity()) return false;
  const next = { ...config };
  inputs.forEach(input => {
    next[input.name] = input.type === 'number' ? input.valueAsNumber : input.value;
  });
  if (inputs.every(input => Object.is(config[input.name], next[input.name]))) return true;

  config = next;
  editRevision = String(BigInt(editRevision) + 1n);
  send('CONFIG_CHANGED', { config });
  return true;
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
    inputs.forEach(input => { input.value = config[input.name] ?? input.defaultValue; });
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

apply?.addEventListener('click', applyConfig);
form.addEventListener('submit', event => event.preventDefault());
validate.addEventListener('click', () => {
  if ((!apply || apply.disabled || applyConfig()) && canValidate) {
    send('REQUEST', { capability: 'config.validate', config });
  }
});

// READY 仅公开能力清单。绑定后所有消息都发回工作台来源。
parent.postMessage({
  type: 'READY', payload: { bridgeVersions: ['1'], requiredCapabilities: [], optionalCapabilities: ['config.validate'] }
}, '*');
