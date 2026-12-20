import {identity} from '../preview/wire-values.js';
import {check, pointFields, sameStream, streamRef} from './stream.js';

/** 目录按设备分页。来源、流和解析修订必须同时相符，不能将同名来源或最新修订当成原对象。 */
export function directoryPage(stream, points, nextAfter, expected) {
  const ref = streamRef(stream.ref, expected.spaceId);
  check(stream.formatVersion === 1 && sameStream(ref, expected));
  const fields = pointFields(stream.fields);
  const rows = points.map(({deviceId, fieldPath, acquisitionPointId}) => {
    const field = fields.find(item => item.fieldPath === fieldPath);
    check(field);
    return {...field, deviceId: identity(deviceId), acquisitionPointId: identity(acquisitionPointId)};
  });

  const ids = new Set(), devices = new Map();
  for (const row of rows) {
    const paths = devices.get(row.deviceId) ?? new Set();
    check(!ids.has(row.acquisitionPointId) && !paths.has(row.fieldPath));
    ids.add(row.acquisitionPointId);
    paths.add(row.fieldPath);
    devices.set(row.deviceId, paths);
  }
  for (const paths of devices.values()) check(paths.size === fields.length);
  if (nextAfter != null) check(identity(nextAfter) === rows.at(-1)?.deviceId);
  return {ref, fields, rows, nextAfter};
}

export function pointTarget(ref, row) {
  return {
    source: ref.sourceInstanceId, stream: ref.streamId,
    streamRevision: ref.streamRevision, parserRevision: ref.parserRevision,
    point: row.acquisitionPointId
  };
}

export function targetStream(space, target) {
  return streamRef({
    spaceId: space, sourceInstanceId: target.source, streamId: target.stream,
    streamRevision: target.streamRevision, parserRevision: target.parserRevision
  }, space);
}

/** 只根据目录核对预期终态。超时后即使未查到设备，也不能据此断言原请求失败。 */
export function compareBatch(rows, batch) {
  const ids = new Map(rows.map(row => [row.acquisitionPointId, row]));
  const conflicts = [];
  let missing = false;
  for (const device of batch) {
    for (const point of device.points) {
      const owner = ids.get(point.acquisitionPointId);
      const existing = rows.find(row => row.deviceId === device.deviceId && row.fieldPath === point.fieldPath);
      if (owner && owner === existing) continue;
      if (owner || existing) {
        const occupied = owner ?? existing;
        conflicts.push(device.deviceId + ' / ' + point.fieldPath + ' → ' + point.acquisitionPointId +
          '，目录中为 ' + occupied.deviceId + ' / ' + occupied.fieldPath + ' → ' + occupied.acquisitionPointId);
      } else missing = true;
    }
  }
  return {confirmed: !missing && !conflicts.length, conflicts};
}

/** 定位从第一页核对，查到目标即停。过期的读取不能再跟随游标。 */
export async function locateRows(api, ref, found, active) {
  const rows = [], seen = new Set();
  let after = null;
  do {
    const page = await api.catalog(ref, after);
    if (!active()) throw new Error('SESSION_ENDED');
    rows.push(...page.rows);
    after = page.nextAfter;
    check(!seen.has(after));
    seen.add(after);
  } while (after && !found(rows));
  return {rows, nextAfter: after};
}
