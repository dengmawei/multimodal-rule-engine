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
export const primary = view => entries.find(item => item.id === (view === 'debug' ? 'graph' : view));

const acquisition = ['source','stream','streamRevision','parserRevision','point'];
const fields = {
  home:[], ingress:acquisition, assets:['asset','member','group','template',...acquisition],
  catalog:['installation'], graph:['graph','revision','node'], debug:['graph','revision','node'],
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
    if (['revision','streamRevision','parserRevision'].includes(key)) revision(value);
    else identity(value);
    route[key] = value;
  }
  if ((route.revision || route.node) && !(route.graph || route.operation)) throw new Error('INVALID_TARGET');
  if (view==='run') checkRunTarget(route);
  if (view==='assets' && [route.asset,route.group,route.template].filter(Boolean).length>1)
    throw new Error('INVALID_TARGET');
  // 采集点必须携带完整来源与两种修订，不能用同名流的当前版本补齐。
  if (acquisition.some(key => params.has(key)) &&
      (!route.source || !route.stream || !route.streamRevision || !route.parserRevision ||
        (view === 'assets' && !route.point))) throw new Error('INVALID_TARGET');
  return route;
}

export function routeSearch(space, view, target = {}) {
  if (!primary(view)) throw new Error('INVALID_TARGET');
  const params = new URLSearchParams({space,view});
  for (const key of fields[view]) {
    if (target[key] != null && target[key] !== '') params.set(key,target[key]);
  }
  readRoute(params);
  return '?' + params;
}
