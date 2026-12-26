import {identity,revision} from '../preview/wire-values.js';
import {checkRunTarget} from '../home/run-target.js';

export const entries = [
  {id:'home', title:'首页', icon:'home', layout:'home'},
  {id:'ingress', title:'数据接入', icon:'ingress', layout:'resources'},
  {id:'assets', title:'业务资产', icon:'assets', layout:'resources'},
  {id:'catalog', title:'算子管理', icon:'box', layout:'resources'},
  {id:'graph', title:'规则编排', icon:'graph', layout:'editor'},
  {id:'run', title:'运行监控', icon:'run', layout:'resources'},
];
// 两个只读子页沿用图定位字段。没有会话内的原事件时不能把链接解释为可写草稿。
export const evidenceView = view => view==='window'||view==='diagnostic';
export function primary(view){
  const entry=view==='diagnostic'?'run':['debug','scenarios','window'].includes(view)?'graph':view;
  return entries.find(item=>item.id===entry);
}

const acquisition = ['source','stream','streamRevision','parserRevision','point'];
const fields = {
  home:[], ingress:acquisition, assets:['asset','member','group','template','category',...acquisition],
  scenarios:['scenario','templateRevision','copyFrom','copyRevision'],
  catalog:['installation'], graph:['graph','revision','node'], debug:['graph','revision','node'],
  window:['graph','revision','node'], diagnostic:['graph','revision','node'],
  run:['operation','runRequest','group','node','graph','version','scope','observedAt','event']
};

// 仅接受可在当前空间重新鉴权的定位字段。拒绝重复身份和孤立的节点、修订，不继承其他页的参数。
export function readRoute(search) {
  const params = new URLSearchParams(search);
  const view = params.get('view');
  if (!view && !params.has('space')) return null;
  if (!primary(view)) throw new Error('INVALID_TARGET');
  const route = {view, space:identity(params.get('space'))};
  const allowed = new Set(['view','space',...fields[view]]);
  for (const [key,value] of params) {
    if (!allowed.has(key) || params.getAll(key).length !== 1) throw new Error('INVALID_TARGET');
    if (['revision','streamRevision','parserRevision','templateRevision','copyRevision'].includes(key)) revision(value);
    else identity(value);
    route[key] = value;
  }
  if ((route.revision || route.node) && !(route.graph || route.operation)) throw new Error('INVALID_TARGET');
  if (evidenceView(view)&&(!route.graph||!route.revision||!route.node)) throw new Error('INVALID_TARGET');
  if (view==='scenarios' && (Boolean(route.scenario)!==Boolean(route.templateRevision) ||
      Boolean(route.copyFrom)!==Boolean(route.copyRevision) || (route.copyFrom&&!route.scenario)))
    throw new Error('INVALID_TARGET');
  if (view==='run') checkRunTarget(route);
  if (view==='assets') {
    const objects=[route.asset,route.group,route.template,route.category,route.source].filter(Boolean);
    if (objects.length>1 || (route.member && objects.length && !route.group) ||
        (route.category && !['templates','assets','groups'].includes(route.category))) throw new Error('INVALID_TARGET');
  }
  // 采集点必须携带完整来源与两种修订，不能用同名流的当前版本补齐。
  if (acquisition.some(key => params.has(key)) &&
      (!route.source || !route.stream || !route.streamRevision || !route.parserRevision ||
        (view === 'assets' && !route.point))) throw new Error('INVALID_TARGET');
  return route;
}

export function routeSearch(space, view, target = {}) {
  // 先检查身份再投影字段，防止丢弃版本信息后把运行链接降级成可编辑的草稿。
  if (!primary(view) || (target.space!=null && target.space!==space) ||
      (view==='run' && target.revision!=null) ||
      ((evidenceView(view)||['graph','debug'].includes(view)) && (target.version!=null || target.scope!=null)))
    throw new Error('INVALID_TARGET');
  const params = new URLSearchParams({space,view});
  for (const key of fields[view]) {
    if (target[key] != null && target[key] !== '') params.set(key,target[key]);
  }
  readRoute(params);
  return '?' + params;
}

// 地址是用户想核对的目标。当前版本、可写性与命令资格仍由业务页回读。
export function locationTarget(route) {
  if (route.view==='scenarios' && route.scenario)
    return ['模板修订 '+route.templateRevision,route.scenario];
  if (route.view==='run' && route.group)
    return [route.version?'运行版 '+route.version:'运行实例',route.graph || route.operation,route.group];
  if (['graph','debug'].includes(route.view) && route.graph)
    return [route.revision?'草稿修订 '+route.revision:'草稿',route.graph];
  if (route.source) return ['流 '+route.streamRevision+' / 解析 '+route.parserRevision,route.stream,route.point].filter(Boolean);
  if (route.view==='assets' && (route.asset || route.group || route.template || route.member))
    return [route.group?'机组':route.template?'模板':'实例',route.group || route.template || route.asset || route.member];
  if (route.installation) return ['安装记录',route.installation];
  return [];
}
