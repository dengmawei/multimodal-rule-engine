import {attention,causes,causeLabel} from '../run/diagnostics.js';

const deliveryCauses=new Set(['PENDING','UNKNOWN','REJECTED','CONFLICT']);
const matchesDelivery=(item,cause)=>item.state===cause && (cause!=='UNKNOWN'||!!item.attemptId);

// 只核对控制服务指定的首因，不按相近时间、同名目标或未结笔数推断另一条因果链。
// 队首只代表可见的交付责任，不能按队首数估算积压或计算完成比例。
function corroborated(row,node) {
  switch(row.cause) {
    case 'MISSING':
      return row.calculation==='WAITING' && node.state==='WAITING' &&
        row.members.some(m=>m.state==='MISSING'||m.state==='EXPIRED'||
          (m.state==='INVALIDATED'&&!!m.invalidReason));
    case 'FAILED':
      return row.calculation==='FAILED' && node.state==='FAILED';
    case 'PENDING':
    case 'UNKNOWN':
    case 'REJECTED':
    case 'CONFLICT':
      return (node.state===row.cause||node.state==='WAITING') &&
        row.delivery===row.cause && row.deliveries.some(d=>matchesDelivery(d,row.cause));
    case 'BACKPRESSURE': return row.queues.some(q=>q.state==='BACKPRESSURE');
    case 'UNCONFIRMED':
      return row.commit==='UNCONFIRMED' && row.frames.some(f=>f.state==='UNCONFIRMED');
    case 'GAP': return row.recovery.some(r=>r.state==='GAP');
    default: return false;
  }
}

export function runAssessment(row,fresh) {
  if (!fresh || row.eventExpired) return {kind:'unknown',title:'状态未知',expired:true};
  if (row.cause==='NONE') return {kind:'none',title:causeLabel(row)};
  // 已获准的控制决定独立于节点和分段观测，不能从阶段缺失反推撤权。
  if(row.cause==='MANAGED_INTERRUPTED'&&row.calculation==='INTERRUPTED'&&row.managedRevision){
    return {kind:'issue',title:causeLabel(row),interrupted:true,
      reason:'受管修订 '+row.managedRevision+' · 写权已撤回，原责任仍保留'};
  }
  // Worker 已确认接管但还没有分区帧。等待输入不证明已有计算、交付或阶段读数。
  if(row.cause==='WAITING_INPUT'&&row.instance==='RUNNING'&&row.calculation==='WAITING'&&
    row.commit==='NONE'&&row.delivery==='NONE'&&!row.frames.length&&!row.deliveries.length){
    return {kind:'unknown',title:'等待输入',reason:'尚无分区提交和交付记录'};
  }

  const node=row.nodes.find(n=>n.nodeId===row.nodeId);
  if (!Object.hasOwn(causes,row.cause) || !node || typeof row.reason!=='string' ||
      !row.reason.trim() || !corroborated(row,node)) {
    return {kind:'unknown',title:'首因未知',reason:'缺少一致的首因证据'};
  }
  return {kind:'issue',title:causeLabel(row),reason:row.reason,node};
}

export function summarizeRuns(items,fresh,seconds) {
  const counts={all:items.length,issue:0,unknown:0};
  const rows=items.map(row=>{
    const assessment=runAssessment(row,fresh);
    const issue=assessment.kind==='issue';
    if (assessment.kind!=='none') counts[assessment.kind]++;
    return {row,assessment,priority:issue && attention(row,seconds)};
  });
  rows.sort((a,b)=>Number(b.priority)-Number(a.priority));
  return {rows,counts};
}

// 同一次运行可带多个机组。运行数按冻结身份去重，缺员和回执只计有对应首因的机组行。
export const focusRanges={
  running:'运行中实例',missing:'等待成员的机组',receipt:'回执待查的机组'
};
export function inRange({row,assessment},range) {
  switch(range) {
    case 'all': return true;
    case 'running': return !assessment.expired && !assessment.interrupted && row.instance==='RUNNING';
    case 'missing': return assessment.kind==='issue' && row.cause==='MISSING';
    case 'receipt': return assessment.kind==='issue' && row.cause==='UNKNOWN';
    default: return assessment.kind===range;
  }
}

export function focusCounts(rows) {
  const runs=new Set();
  let missing=0,receipt=0;
  for (const entry of rows) {
    const {operationId,graphId,runScope,version}=entry.row;
    if (inRange(entry,'running')) runs.add(JSON.stringify([operationId,graphId,runScope,version]));
    if (inRange(entry,'missing')) missing++;
    if (inRange(entry,'receipt')) receipt++;
  }
  return {running:runs.size,missing,receipt};
}

export function emptyFilters() {
  return {range:'all',instance:'',target:'',from:'',until:''};
}

// 只列本行确实看到的成员状态，未知成员不作有效计数，也不把可见成员总量当成应到数。
export function memberFacts(members) {
  const counts=new Map();
  for (const {state} of members) counts.set(state,(counts.get(state)??0)+1);
  return [['VALID','有效'],['EXPIRED','到期'],['INVALIDATED','明确失效'],['MISSING','缺少'],['RECOVERED','已恢复']]
    .filter(([state])=>counts.has(state))
    .map(([state,name])=>name+' '+counts.get(state)).join(' · ');
}

// 时间筛选只作用于行观测时间。输入按浏览器本地分钟解释，结束分钟包含在内。
export function filterRuns(rows,{range,instance,target,from,until},query,cause) {
  const term=query.trim().toLowerCase();
  const start=from?Date.parse(from):-Infinity;
  const end=until?Date.parse(until)+60000:Infinity;
  return rows.filter(entry=>{
    const {row,assessment}=entry;
    if (!inRange(entry,range)) return false;
    if (cause && (assessment.kind!=='issue'||row.cause!==cause)) return false;
    if (instance && (assessment.expired||(assessment.interrupted?'INTERRUPTED':row.instance)!==instance)) return false;
    // 目标与交付首因须落在同一条责任上，不能把 A 的未知回执算给已确认的 B。
    if (target) {
      const requireCause=(cause||range==='receipt'||range==='issue') && deliveryCauses.has(row.cause);
      if (!row.deliveries.some(d=>d.targetId===target && (!requireCause||matchesDelivery(d,row.cause)))) return false;
    }
    const at=Date.parse(row.observedAt);
    if (!(at>=start && at<end)) return false;
    if (!term) return true;
    return [row.graphId,row.title,row.operationId,row.groupId,row.version,row.runScope,row.nodeId,
      ...row.members.map(m=>m.assetId),...row.nodes.flatMap(n=>[n.nodeId,n.operatorType]),
      ...row.deliveries.map(d=>d.targetId)].some(v=>typeof v==='string' && v.toLowerCase().includes(term));
  });
}
