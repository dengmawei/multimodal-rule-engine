import {attention,causes,causeLabel} from '../run/diagnostics.js';

// 只核对控制服务指定的首因，不按相近时间、同名目标或未结笔数推断另一条因果链。
// 队首只代表可见的交付责任，不能按队首数估算积压或计算完成比例。
function corroborated(row,node) {
  switch(row.cause) {
    case 'MISSING':
      return row.calculation==='WAITING' && node.state==='WAITING' &&
        row.members.some(m=>m.state==='MISSING'||m.state==='EXPIRED');
    case 'FAILED':
      return row.calculation==='FAILED' && node.state==='FAILED';
    case 'PENDING':
    case 'UNKNOWN':
    case 'REJECTED':
    case 'CONFLICT':
      return (node.state===row.cause||node.state==='WAITING') &&
        row.delivery===row.cause && row.deliveries.some(d=>
        d.state===row.cause && (d.state!=='UNKNOWN'||!!d.attemptId));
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
