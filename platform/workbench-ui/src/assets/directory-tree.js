import {identity,revision} from '../preview/wire-values.js';
import {check} from '../acquisition/stream.js';
import {bindingMatches,unique} from './model.js';

export const kinds = {TREE:'下级机组',GROUP_POINT:'组级测点',PART:'直接部件',PRODUCTION:'生产关联'};
export const scopes = {direct:'直属成员',subtree:'含下级',linked:'含一跳生产关联'};

function sameIds(actual,expected) {
  const ids = new Set(unique(actual));
  check(ids.size === expected.length && expected.every(id => ids.has(id)));
}

// 服务按组返回整张关系图。成员可能出现在多个分支，三种统计范围仍取服务去重结果。
export function treeRows(groups,assets,edges) {
  const nodes = new Map(groups.map(g => [g.groupId,{...g,children:[]}]));
  const children = new Set(), members = new Set(), rows = [];
  for (const {kind,parent,target} of edges) {
    if (kind !== 'TREE') continue;
    check(nodes.has(parent) && nodes.has(target) && !children.has(target));
    nodes.get(parent).children.push(target);
    children.add(target);
  }
  const roots = groups.filter(g => !children.has(g.groupId));
  const stack = roots.reverse().map(g => ({id:g.groupId,depth:0}));
  let count = 0;
  while (stack.length) {
    const {id,depth} = stack.pop(), node = nodes.get(id);
    rows.push({id,depth,group:true});
    count++;
    for (const member of node.members) {
      rows.push({id:member,depth:depth+1,group:false});
      members.add(member);
    }
    for (const child of node.children.reverse()) stack.push({id:child,depth:depth+1});
  }
  check(count === groups.length);
  for (const {assetId:id} of assets) if (!members.has(id)) rows.push({id,depth:0,group:false});
  return rows;
}

function validateScope(scope) {
  for (const key of Object.keys(scopes)) unique(scope[key]);
  check(scope.direct.every(id => scope.subtree.includes(id)) &&
    scope.subtree.every(id => scope.linked.includes(id)));
}

export function verifyGraph(data,group,graph) {
  if (graph.directoryRevision !== data.directoryRevision) throw {code:'ASSET_REVISION_CONFLICT'};
  validateScope(graph.scope);
  sameIds(graph.scope.direct,group.members);
  for (const edge of graph.relations) {
    check(Object.hasOwn(kinds,edge.kind));
    for (const key of ['parent','role','target']) identity(edge[key]);
  }
  treeRows(data.groups,data.assets,graph.relations);
  return graph;
}

export function verifyPlan(data,kind,body,result) {
  if (kind === 'relations') {
    check(revision(result.directoryRevision) === revision(body.expectedRevision)+1n);
    unique(result.impacts,'groupId');
    for (const impact of result.impacts) {
      validateScope(impact.before);
      validateScope(impact.after);
      check(Array.isArray(impact.snapshots));
    }
  } else {
    const asset = data.assets.find(a => a.assetId === body.id);
    check(result.id === body.id && result.fromTemplate === data.inheritedRevisions[body.id] &&
      result.toTemplate === body.templateRevision && revision(result.revision) === revision(asset.revision)+1n);
    sameIds(result.added,body.points.map(p => p.businessPointId));
    sameIds(result.retainedBindings,asset.points.filter(p => p.binding).map(p => p.businessPointId));
    unique(result.pendingAttributes);
    sameIds(result.affectedGroups,data.groups.filter(g => g.members.includes(body.id)).map(g => g.groupId));
  }
  return result;
}

// 变更回执后逐项回读。即使绑定 ID 相同，也不能接受来源或修订漂移。
export function verifyInstance(previous,fresh,body,receipt) {
  const old = previous.assets.find(a => a.assetId === body.id);
  const current = fresh.assets.find(a => a.assetId === body.id);
  check(current.revision === receipt.revision && current.templateId === old.templateId &&
    revision(current.revision) === revision(body.expectedRevision)+1n &&
    fresh.inheritedRevisions[body.id] === (body.templateRevision ?? previous.inheritedRevisions[body.id]));
  const byId = new Map(current.points.map(p => [p.businessPointId,p]));
  for (const point of old.points) {
    const next = byId.get(point.businessPointId);
    check(next && next.templatePointId === point.templatePointId &&
      (point.binding ? bindingMatches(next.binding,point.binding) &&
        next.binding.bindingRevision === point.binding.bindingRevision : !next.binding));
  }
  for (const mapping of body.points ?? []) {
    const added = byId.get(mapping.businessPointId);
    check(added && !added.binding && added.templatePointId === mapping.templatePointId);
  }
  for (const [key,value] of Object.entries(body.attributes ?? previous.attributes[body.id] ?? {}))
    check(fresh.attributes[body.id]?.[key] === value);
}
