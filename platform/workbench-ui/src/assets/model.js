import {identity, revision} from '../preview/wire-values.js';
import {check, sameStream, streamRef} from '../acquisition/stream.js';

export const types = ['FLOAT64', 'INT32', 'INT64', 'BOOLEAN', 'STRING'];

export function unique(rows, key) {
  check(Array.isArray(rows));
  const ids = rows.map(row => identity(key ? row[key] : row));
  check(new Set(ids).size === ids.length);
  return ids;
}

// 类型相同的两端温度不能互换。点码和用途都要核对，编号不代表设备归属。
export function mismatch(point, row) {
  if (!row) return '请选择采集点。';
  if (point.pointCode !== row.pointCode ||
      (['de','nde'].includes(point.pointCode) && row.fieldPath !== 'properties.' + point.pointCode))
    return '点位用途不符，请核对点码与字段路径。';
  if (point.type !== row.type) return '类型不兼容，需要 ' + point.type + '。';
  if (point.unit !== row.unit) return '单位不兼容，需要 ' + point.unit + '。';
  return '';
}

export function bindingMatches(binding, selection) {
  return binding && sameStream(binding.stream, selection.stream) &&
    ['deviceId','fieldPath','acquisitionPointId'].every(key => binding[key] === selection[key]);
}

// 首绑从 1 开始。换绑即使仍用同一设备，也必须读到本次变更对应的绑定修订。
export function bindingConfirmed(before, binding, selection) {
  return !!bindingMatches(binding,selection) &&
    revision(binding.bindingRevision) === revision(before?.bindingRevision ?? '0') + 1n;
}

// 单点只返回定位和修订，不产生运行快照或变更授权。未绑定的点可定位到实例，但不能作为输入。
export function pointChoices(data) {
  const templates = new Map(data.templates.map(t => [t.templateId,t.revision]));
  return data.assets.flatMap(asset => asset.points.map(point => {
    const {assetId,templateId,revision} = asset;
    const {businessPointId,templatePointId,pointCode,type,unit,binding} = point;
    const reference = {spaceId:data.spaceId,assetId,assetRevision:revision,templateId,
      templateRevision:data.inheritedRevisions?.[assetId] ?? templates.get(templateId),businessPointId,templatePointId,pointCode,type,unit,
      binding:binding && {...binding,stream:{...binding.stream}}};
    return {id:JSON.stringify([assetId,businessPointId]),revision,label:assetId+' · '+point.name,
      detail:[asset.name,templateId,businessPointId,pointCode,unit,binding?.deviceId,binding?.acquisitionPointId,
        binding?.fieldPath,binding?.stream.sourceInstanceId,binding?.stream.streamId].join(' '),data:reference,disabled:!binding};
  }));
}

export function snapshotRef(ref, space, groupId) {
  check(ref.spaceId === space && ref.groupId === groupId);
  revision(ref.revision);
  check(typeof ref.contentDigest === 'string' && /^sha256:[a-f0-9]{64}$/.test(ref.contentDigest));
  return ref;
}

function checkPoint(point) {
  identity(point.pointCode);
  check(types.includes(point.type) && typeof point.unit === 'string' && point.unit.trim());
  check(typeof point.name === 'string' && point.name.trim());
}

/** 整体校验授权目录。成员缺绑仍属于机组，不能从已有绑定反推成员范围。 */
export function directory(data, space) {
  check(data.spaceId === space && typeof data.writable === 'boolean');
  unique(data.templates,'templateId');
  unique(data.assets,'assetId');
  unique(data.groups,'groupId');
  for (const template of data.templates) {
    revision(template.revision);
    unique(template.points,'templatePointId');
    unique(template.points,'pointCode');
    template.points.forEach(checkPoint);
  }

  const templates = new Map(data.templates.map(t => [t.templateId,t]));
  for (const asset of data.assets) {
    revision(asset.revision);
    const template = templates.get(asset.templateId);
    check(template);
    unique(asset.points,'pointCode');
    unique(asset.points,'businessPointId');
    const inherited = asset.points.filter(p => p.templatePointId);
    // 新版模板只追加点。旧实例仍按实际继承版本核对完整点集。
    let count = template.points.length;
    if (data.inheritedRevisions !== undefined || data.versions !== undefined) {
      const actual = data.inheritedRevisions[asset.assetId];
      check(revision(actual) <= revision(template.revision));
      const versions = data.versions.filter(v => v.templateId === asset.templateId && v.revision === actual);
      check(versions.length === 1);
      count = versions[0].pointCount;
      check(Number.isInteger(count) && count > 0 && count <= template.points.length &&
        (actual !== template.revision || count === template.points.length));
    }
    check(inherited.length === count);
    for (const spec of template.points.slice(0,count)) {
      const point = inherited.find(p => p.templatePointId === spec.templatePointId);
      check(point && ['pointCode','type','unit'].every(key => spec[key] === point[key]));
    }
    for (const point of asset.points) {
      checkPoint(point);
      const b = point.binding;
      if (!b) continue;
      streamRef(b.stream,space);
      identity(b.acquisitionPointId);
      identity(b.deviceId);
      revision(b.bindingRevision);
      check(typeof b.fieldPath === 'string' && b.fieldPath.startsWith('properties.'));
    }
  }

  const assets = new Set(data.assets.map(a => a.assetId));
  for (const group of data.groups) {
    revision(group.revision);
    check(unique(group.members,null).every(id => assets.has(id)));
    unique(group.snapshots,'revision');
    for (const ref of group.snapshots) snapshotRef(ref,space,group.groupId);
  }
  return data;
}

/** 历史和差异来自同一授权响应。拒绝错版、静默少人或与候选不一致的差异。 */
export function comparison(result, ref, group) {
  const {before, added, removed, missing} = result;
  const actual = snapshotRef(before.ref,ref.spaceId,group.groupId);
  check(actual.revision === ref.revision && actual.contentDigest === ref.contentDigest &&
    result.groupRevision === group.revision);
  const old = new Set(unique(before.members,null));
  const current = new Set(group.members);
  const equal = (rows, expected) => check(unique(rows,null).length === expected.size && rows.every(id => expected.has(id)));
  equal(Object.keys(before.bindings),old);
  equal(result.members,current);
  equal(added,new Set(group.members.filter(id => !old.has(id))));
  equal(removed,new Set(before.members.filter(id => !current.has(id))));
  check(unique(missing,null).every(id => current.has(id)));
  const changes = unique(result.bindingChanges,null);
  check(changes.every(id => current.has(id) || old.has(id)) &&
    [...added,...removed,...missing].every(id => changes.includes(id)));
  streamRef(before.stream.ref,ref.spaceId);
  identity(before.template.templatePointId);
  for (const id of old) {
    const b = before.bindings[id];
    identity(b.businessPointId);
    identity(b.acquisitionPointId);
    identity(b.deviceId);
    revision(b.bindingRevision);
  }
  return result;
}
