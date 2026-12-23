import {validId} from '../acquisition/stream.js';
import {directory, types} from './model.js';

// 统计对象是实例，机组交叠和关系回指都不能多算。关系取树内成员的一跳目标。
export function scopeCounts(direct, groups, relations) {
  const members = new Set(direct);
  for (const group of groups) for (const id of group.members) members.add(id);
  const linked = new Set(members);
  for (const id of members) for (const other of relations.get(id) ?? []) linked.add(other);
  return [new Set(direct).size,members.size,linked.size];
}

// 预演仅返回目标修订及选中实例，避免把未选实例当成新版校验。业务点 ID 仍在整个空间检查。
export function upgrade(data, templateId, spec, selected) {
  const template = data.templates.find(t => t.templateId === templateId);
  if (!template || !validId(spec.templatePointId) || !validId(spec.pointCode) ||
      !spec.name.trim() || !types.includes(spec.type) || !spec.unit.trim())
    throw new Error('请填写有效的模板点 ID、点码、名称、类型和单位。');
  if (template.points.some(p => p.templatePointId === spec.templatePointId || p.pointCode === spec.pointCode))
    throw new Error('模板点 ID 或点码已使用。');
  const ids = new Set(selected);
  const targets = data.assets.filter(a => a.templateId === templateId && ids.has(a.assetId));
  if (!ids.size || targets.length !== selected.length)
    throw new Error('请选择同一模板的有效实例。');
  if (data.inheritedRevisions && targets.some(a => data.inheritedRevisions[a.assetId] !== template.revision))
    throw new Error('请先将所选实例升级到当前模板修订，再预演新增点。');
  const used = new Set(data.assets.flatMap(a => a.points.map(p => p.businessPointId)));
  const next = row => String(BigInt(row.revision)+1n);
  const assets = targets.map(asset => {
    const businessPointId = asset.assetId+'.'+spec.pointCode;
    if (!validId(businessPointId) || used.has(businessPointId) || asset.points.some(p => p.pointCode === spec.pointCode))
      throw new Error(asset.assetId+' 存在点码冲突或新业务点 ID 不可用。请调整点码。');
    used.add(businessPointId);
    return {...asset,revision:next(asset),points:[...asset.points,{...spec,businessPointId,binding:null}]};
  });
  const updated = {...template,revision:next(template),points:[...template.points,spec]};
  const preview = directory({spaceId:data.spaceId,writable:false,templates:[updated],assets,groups:[]},data.spaceId);
  return {template:updated,assets:preview.assets};
}
