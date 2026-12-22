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

// 仅预演增量继承。整批检查扩展点及空间内业务点身份冲突，保留原测点和绑定对象，不触碰冻结引用。
export function upgrade(data, templateId, spec) {
  const template = data.templates.find(t => t.templateId === templateId);
  if (!template || !validId(spec.templatePointId) || !validId(spec.pointCode) ||
      !spec.name.trim() || !types.includes(spec.type) || !spec.unit.trim())
    throw new Error('请填写有效的模板点 ID、点码、名称、类型和单位。');
  if (template.points.some(p => p.templatePointId === spec.templatePointId || p.pointCode === spec.pointCode))
    throw new Error('模板点 ID 或点码已使用。');
  const used = new Set(data.assets.flatMap(a => a.points.map(p => p.businessPointId)));
  const next = row => String(BigInt(row.revision)+1n);
  const assets = data.assets.map(asset => {
    if (asset.templateId !== templateId) return asset;
    const businessPointId = asset.assetId+'.'+spec.pointCode;
    if (!validId(businessPointId) || used.has(businessPointId) || asset.points.some(p => p.pointCode === spec.pointCode))
      throw new Error(asset.assetId+' 存在点码冲突或新业务点 ID 不可用。请调整点码。');
    used.add(businessPointId);
    return {...asset,revision:next(asset),points:[...asset.points,{...spec,businessPointId,binding:null}]};
  });
  const templates = data.templates.map(t => t === template ?
    {...t,revision:next(t),points:[...t.points,spec]} : t);
  return directory({...data,templates,assets},data.spaceId);
}
