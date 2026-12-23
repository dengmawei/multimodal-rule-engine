import {shallowReactive} from 'vue';
import {matchRun,targetNotice} from './run-target.js';

const visitsByMonitor=new WeakMap();
const limit=5;
export const visitKey=target=>JSON.stringify([target.graph,target.operation,target.scope,
  target.version,target.group,target.node,target.event]);

// 监控对象随空间会话销毁。只保留定位字段，名称、节点可见性和事件有效性每次从授权投影重读。
export function runVisits(monitor) {
  if (!visitsByMonitor.has(monitor)) {
    const visits=shallowReactive({
      recent:[],pins:[],limit,
      remember(target) {
        if (visits.recent.length && visitKey(visits.recent[0])===visitKey(target)) return;
        visits.recent=[target,...visits.recent.filter(item=>visitKey(item)!==visitKey(target))].slice(0,limit);
      },
      pinned(target) {
        return visits.pins.some(item=>visitKey(item)===visitKey(target));
      },
      toggle(target) {
        if (visits.pinned(target)) visits.pins=visits.pins.filter(item=>visitKey(item)!==visitKey(target));
        else if (visits.pins.length<limit) visits.pins=[target,...visits.pins];
      },
      clear() {
        visits.recent=[];
        visits.pins=[];
      }
    });
    visitsByMonitor.set(monitor,visits);
  }
  return visitsByMonitor.get(monitor);
}

export function resolveVisit(items,target) {
  const row=items.find(item=>matchRun(item,target));
  const warning=targetNotice(row,target);
  return {target,warning,row:warning?null:row};
}
