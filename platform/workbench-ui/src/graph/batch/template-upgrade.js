import {canonicalWireValue, revision} from '../../preview/wire-values.js';
import {inRange} from '../../api/scenario-api.js';
import {changeValidity,draftRevision,fieldChange} from '../form-model.js';
import {configForPage} from '../configuration-wire.js';

const equal = (a,b) => canonicalWireValue(a) === canonicalWireValue(b);

// 来源只信服务回读。上次采用的参数版本是编辑记录，不改写实例的原始来源或包代次。
export function compareTemplate(items, state) {
  const {draft,templateSource:source} = state;
  const item = items.find(i => i.templateId === source.templateId);
  if (!item || item.state !== 'ACTIVE') throw new Error('模板已停用或不可见。');
  const last = draft.editor.parameterUpgrade;
  const base = last?.templateId === source.templateId && last.original === source.templateRevision
    ? last.revision : source.templateRevision;
  const before = item.revisions.find(r => r.revision === base);
  const after = item.revisions.find(r => r.revision === item.currentRevision);
  if (!before || revision(base) < revision(source.templateRevision)) throw new Error('原版声明缺失，请核对模板修订。');
  if (revision(after.revision) <= revision(base)) throw new Error('已是最新参数版本。');

  // 现有模板接口仅允许改关联节点的有效期。角色、输出、字段位置变化必须重新创建并核验。
  const from = before.parameters[0], to = after.parameters[0];
  if (!equal(before.inputs,after.inputs) || !equal(before.outputs,after.outputs) ||
      before.parameters.length !== 1 || after.parameters.length !== 1 ||
      ![from,to].every(p => p.id === 'validForMillis' && p.range?.unit === 'ms') ||
      from.range.nodeId !== to.range.nodeId)
    throw new Error('输入、输出或参数声明不兼容，请从新版创建独立草稿。');

  const nodes = draft.graph.nodes.filter(n => n.operatorType === 'gewu.member.association');
  if (nodes.length !== 1 || nodes[0].nodeId !== from.range.nodeId) throw new Error('关联节点已变更，请核对画布。');
  const node = nodes[0];
  const value = configForPage(node.configJson).validForMillis;
  if (!Number.isSafeInteger(value) || !Number.isSafeInteger(Number(to.defaultValue)))
    throw new Error('无法无损读取有效期。');
  const local = String(value);
  const canKeep = inRange(to.range,local);
  const conflict = !canKeep || (local !== from.defaultValue && local !== to.defaultValue && from.defaultValue !== to.defaultValue);
  return {base,latest:after.revision,from,to,local,node,canKeep,conflict,
    choice:conflict ? '' : local === from.defaultValue ? 'latest' : 'local'};
}

export function upgradePatch(space,state,diff,choice) {
  const value = choice === 'latest' ? diff.to.defaultValue : diff.local;
  if (!['latest','local'].includes(choice) || !inRange(diff.to.range,value)) throw new Error('请先解决参数冲突。');
  const event = fieldChange(draftRevision(space,state),diff.node,'validForMillis',Number(value));
  const {node,configJson} = changeValidity(space,state,event);
  const {draft,templateSource} = state;
  const parameterUpgrade = {templateId:templateSource.templateId,original:templateSource.templateRevision,
    revision:diff.latest,choice};
  return {graph:{...draft.graph,nodes:draft.graph.nodes.map(n => n === node ? {...n,configJson} : n)},
    editor:{...draft.editor,parameterUpgrade}};
}
