import {check, position, validId} from './stream.js';

function matches(type, value, literal) {
  switch (type) {
    case 'FLOAT64': return Number.isFinite(value);
    case 'INT32': return Number.isInteger(value) && value >= -2147483648 && value <= 2147483647 &&
      /^-?\d+$/.test(literal);
    case 'INT64': return typeof value === 'string' && int64(value);
    case 'STRING': return typeof value === 'string';
    case 'BOOLEAN': return typeof value === 'boolean';
  }
  return false;
}

function int64(text) {
  return /^(0|-?[1-9]\d{0,18})$/.test(text) && BigInt(text) >= -9223372036854775808n &&
    BigInt(text) <= 9223372036854775807n;
}

/** 仅核对预览。原文保留整数精度和 JSON 类型，服务端的解析拒绝优先于本地核对。
 *  只回显声明过的设备标量，额外的报文字段、连接配置和异常正文均不进入视图。 */
export function inspectSample({partition, position: offset, rawJson, pointer}, fields) {
  check(Number.isInteger(partition) && partition >= 0 && partition <= 2147483647);
  return {partition, position: position(offset), ...inspectJson(rawJson, fields, pointer)};
}

// 本地试解析没有 Kafka 位点，不能生成登记候选或推进正式进度。
export function inspectJson(rawJson, fields, pointer = '') {
  const source = {deviceId:'', timestamp:'', values:null, rawJson:''};
  check(typeof rawJson === 'string');
  const literals = new Map();
  let raw;
  try {
    raw = JSON.parse(rawJson, function (key, value, context) {
      if (context?.source) {
        if (!literals.has(this)) literals.set(this, new Map());
        literals.get(this).set(key, context.source);
      }
      return value;
    });
  } catch {
    return {...source, error: '报文不是有效的 JSON'};
  }
  // JSON.parse 会吞掉同名键。v1 只含根对象和 properties 两层，按对象核对解码后的键名。
  const keys = new Set();
  let depth = 0;
  for (const [token, name] of rawJson.matchAll(/("(?:[^"\\]|\\.)*")\s*:|"(?:[^"\\]|\\.)*"|[{}]/g)) {
    if (name) {
      const key = depth + ':' + JSON.parse(name);
      if (keys.has(key)) return {...source, error:'JSON 含重复字段'};
      keys.add(key);
    } else if (token === '{') depth++;
    else if (token === '}') depth--;
  }
  if (!raw || typeof raw !== 'object' || Array.isArray(raw) ||
      Object.keys(raw).some(k => !['deviceId', 'timestamp', 'properties'].includes(k))) {
    return {...source, error: '报文顶层字段不符合声明'};
  }

  const {deviceId, timestamp, properties} = raw;
  const deviceOk = validId(deviceId);
  const time = literals.get(raw)?.get('timestamp') ?? (Number.isSafeInteger(timestamp) ? String(timestamp) : '');
  const timeOk = typeof timestamp === 'number' && int64(time);
  const propertiesOk = properties && typeof properties === 'object' && !Array.isArray(properties);
  const visible = propertiesOk && Object.keys(properties).every(key =>
    fields.some(field => field.fieldPath === 'properties.' + key) && typeof properties[key] !== 'object');

  const values = fields.map(field => {
    const key = field.fieldPath.slice('properties.'.length);
    const value = propertiesOk && Object.hasOwn(properties, key) ? properties[key] : undefined;
    const literal = literals.get(properties)?.get(key) ?? JSON.stringify(value);
    return {
      ...field,
      literal: value === undefined ? '缺失' : value !== null && typeof value === 'object' ? '非标量' : literal,
      invalid: !matches(field.type, value, literal)
    };
  });
  const bad = values.find(v => v.invalid);
  const location = !deviceOk ? '/deviceId' : !timeOk ? '/timestamp' : !propertiesOk ? '/properties' :
    bad ? '/' + bad.fieldPath.replace('.', '/') : '';
  const error = pointer || location;
  return {
    ...source, deviceId: deviceOk ? deviceId : '', timestamp: timeOk ? time : '', values,
    rawJson: visible && deviceOk && timeOk ? rawJson : '',
    error: error ? '解析失败 · ' + error : ''
  };
}
