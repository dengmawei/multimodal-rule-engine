import {identity} from '../preview/wire-values.js';

// 首页链接只保存观测身份。原因、恢复结果和是否过期一律取监控投影。
export function runTarget(row){
  return {
    operation:row.operationId,group:row.groupId,node:row.nodeId,
    graph:row.graphId,scope:row.runScope,version:row.version,
    observedAt:row.observedAt.endsWith('Z')?row.observedAt:new Date(row.observedAt).toISOString(),event:row.eventId
  };
}

export function checkRunTarget(target){
  if(target.node&&!target.group)throw new Error('INVALID_TARGET');
  if(target.group&&(!target.operation||target.runRequest))throw new Error('INVALID_TARGET');
  if(!['graph','scope','version','observedAt','event'].some(key=>target[key]!=null))return;
  if(!target.group||!target.graph||!target.scope||!target.version||!target.observedAt)
    throw new Error('INVALID_TARGET');
  identity(target.observedAt);
  if(!/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z$/.test(target.observedAt)
    ||!Number.isFinite(Date.parse(target.observedAt)))throw new Error('INVALID_TARGET');
}

export function matchRun(row,target){
  return row.operationId===target.operation&&row.groupId===target.group&&
    (!target.scope||(row.runScope===target.scope&&row.graphId===target.graph&&row.version===target.version));
}

export function targetNotice(row,target){
  if(!row)return '原运行实例已失效，当前状态未知。请在总览重新查询。';
  if(target.observedAt&&Date.parse(row.observedAt)<Date.parse(target.observedAt))
    return '尚未收到该时刻的观测，当前状态未知。';
  if(row.eventExpired || (target.event&&row.eventId!==target.event))
    return '原事件已失效，原事件状态未知。请核对该实例的最新观测。';
  if(target.node&&!row.nodes.some(n=>n.nodeId===target.node))
    return '原节点已失效，请重新定位。';
  return '';
}
