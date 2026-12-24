import {pointChoices} from '../../assets/model.js';

// 与画布选点共用目录中的稳定身份和修订。输入侧禁选未绑定点，输出侧则需确认点仍未被占用。
// 目录只能否决过期的候选，不能单凭目录缺项推断允许建点。
export function verifyPointChoices(directory, target) {
  if (!directory || !target.candidates) return target;
  const points = new Map(pointChoices(directory).map(({id,data}) => [id,data]));
  const assets = new Map(directory.assets.map(asset => [asset.assetId,asset]));
  const candidates = target.candidates.map(row => {
    const asset = assets.get(row.assetId);
    const point = points.get(JSON.stringify([row.assetId,row.businessPointId]));
    const valid = directory.spaceId === target.spaceId && asset && asset.revision === row.assetRevision &&
      target.templatePointId && (row.status === 'MISSING'
        ? !asset.points.some(p => p.templatePointId === target.templatePointId)
        : point && point.templatePointId === target.templatePointId && !point.binding);
    return valid ? row : {...row,compatible:false};
  });
  return {...target,candidates};
}

// 候选范围由资产侧提供。按对象记录意图，不能把缺点状态改成已绑定，不能把未知状态当成缺点。
export function pointScope(target, intent) {
  const rows = target.candidates ?? [];
  const current = intent?.target === target.id && Array.isArray(intent.create) && Array.isArray(intent.excluded)
    && intent.scopeRevision === target.scopeRevision
    && intent.bindingRevision === target.bindingRevision;
  const excluded = new Set(current ? intent.excluded : []);
  const create = new Set(current ? intent.create : []);
  const seen = new Set();
  const issues = [];
  const groups = {reuse:[], missing:[], create:[], excluded:[], conflict:[]};

  if (!rows.length || !target.scopeRevision || (intent && !current))
    issues.push('对象范围缺失或修订已变，请重新核对。');

  for (const row of rows) {
    const id = row.assetId;
    if (!id || seen.has(id)) issues.push('对象身份缺失或重复。');
    seen.add(id);

    if (excluded.has(id)) groups.excluded.push(id);
    else if (row.compatible !== true) groups.conflict.push(id);
    else if (row.status === 'UNBOUND' && row.businessPointId) groups.reuse.push(id);
    else if (row.status === 'MISSING' && row.canCreate === true)
      groups[create.has(id) ? 'create' : 'missing'].push(id);
    else groups.conflict.push(id);
  }

  if (current && (intent.create.length !== groups.create.length || intent.excluded.length !== groups.excluded.length ||
      create.size !== intent.create.length || excluded.size !== intent.excluded.length))
    issues.push('建点或排除清单已失效，请重新核对。');
  if (groups.missing.length) issues.push('存在缺失测点，请确认随发布建点或排除对象。');
  if (groups.conflict.length) issues.push('存在直报、已占用或不兼容的测点，请核对来源。');
  if (rows.length && groups.excluded.length === rows.length) issues.push('没有可写入的对象。');
  return {...groups, issues};
}

export function pointIntent(target, create, excluded) {
  return {target:target.id, bindingRevision:target.bindingRevision,
    scopeRevision:target.scopeRevision, create, excluded};
}
