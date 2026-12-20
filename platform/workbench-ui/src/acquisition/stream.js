import {identity, revision} from '../preview/wire-values.js';

export function check(valid) {
  if (!valid) throw new Error('RESPONSE_INVALID');
}

export function streamRef(value, space) {
  check(value.spaceId === space);
  revision(value.streamRevision);
  revision(value.parserRevision);
  return {
    spaceId: identity(value.spaceId),
    sourceInstanceId: identity(value.sourceInstanceId),
    streamId: identity(value.streamId),
    streamRevision: value.streamRevision,
    parserRevision: value.parserRevision
  };
}

export function sameStream(a, b) {
  return a.spaceId === b.spaceId && a.sourceInstanceId === b.sourceInstanceId &&
    a.streamId === b.streamId && a.streamRevision === b.streamRevision &&
    a.parserRevision === b.parserRevision;
}

/** 只接受单值流声明。字段路径是直接子键，不能作为表达式执行。 */
export function pointFields(fields) {
  check(Array.isArray(fields) && fields.length > 0);
  const paths = new Set(), codes = new Set();
  return fields.map(({fieldPath, pointCode, type, unit}) => {
    check(typeof fieldPath === 'string' && /^properties\.[A-Za-z0-9_][A-Za-z0-9_-]{0,127}$/.test(fieldPath));
    check(!paths.has(fieldPath) && !codes.has(pointCode));
    paths.add(fieldPath);
    codes.add(pointCode);
    check(type.kind === 'primitive' && ['FLOAT64', 'INT32', 'INT64', 'STRING', 'BOOLEAN'].includes(type.data));
    check(typeof unit === 'string' && unit.trim());
    return {fieldPath, pointCode: identity(pointCode), type: type.data, unit};
  });
}

export function position(value) {
  check(revision(value) <= 9223372036854775807n);
  return value;
}

export function validId(value) {
  try { identity(value); return true; } catch { return false; }
}

export function fieldName(path) {
  if (path === 'properties.de') return '驱动端';
  if (path === 'properties.nde') return '非驱动端';
  return path.slice('properties.'.length);
}

/** 设备重复上报不新增登记行。一个设备必须同时提交本修订全部路径，点号由操作者确认。 */
export function registrationRows(samples, fields, catalog) {
  const devices = new Set(samples.map(row => row.deviceId));
  const existing = new Map(catalog.map(row => [[row.deviceId, row.fieldPath].join('/'), row.acquisitionPointId]));
  return Array.from(devices, deviceId => ({
    deviceId,
    selected: true,
    points: fields.map(({fieldPath}) => ({
      fieldPath, acquisitionPointId: existing.get([deviceId, fieldPath].join('/')) ?? ''
    }))
  }));
}

export function batchError(rows) {
  if (!rows.length) return '请选择要登记的设备。';
  const seen = new Set();
  for (const row of rows) {
    for (const point of row.points) {
      const id = point.acquisitionPointId;
      if (!id) return '请填写所选设备的全部采集点 ID。';
      if (!validId(id)) return row.deviceId + ' 的 ' + point.fieldPath + ' 点号格式无效。';
      if (seen.has(id)) return '同批采集点 ID 重复：' + id;
      seen.add(id);
    }
  }
  return '';
}
