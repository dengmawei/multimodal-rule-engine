import {identity,revision} from '../preview/wire-values.js';
import {assertionVerdict} from '../graph/trial-report.js';

// 仅比较服务已授权的同一输入、同一节点两份结果。轮询帧数不代表样本覆盖率。
export function memberCoverage(row) {
  const valid=row.members.filter(m=>m.state==='VALID'||m.state==='RECOVERED').length;
  return {valid,complete:valid===row.expectedMembers && valid>0};
}

export function captureKey(space,row,node) {
  return JSON.stringify([space,row.graphId,row.operationId,row.runScope,row.version,row.ownerEpoch,
    row.groupId,row.eventId,node.nodeId,row.latestVersion,row.graphRevision,row.planFingerprint]);
}

const decimal=value=>typeof value==='string' && /^-?\d+(\.\d+)?$/.test(value) && value.length<=128;

// 采样位置由服务在当前节点内连续编号。摘要与业务位置缺一不可，同值新位置仍保留。
export function readPair(row,node) {
  const sample=node.sample;
  if (!sample) return null;
  const {position,inputDigest,trial}=sample;
  revision(position);
  if (typeof inputDigest!=='string'||!/^sha256:[a-f0-9]{64}$/.test(inputDigest)) throw new Error('INVALID_SAMPLE');
  const pair={position,inputDigest,status:'INCONCLUSIVE'};
  if (!decimal(sample.value)||typeof sample.unit!=='string'||!sample.unit.trim()) return pair;
  if (node.reading && (node.reading.value!==sample.value||node.reading.unit!==sample.unit)) return pair;
  pair.value=sample.value;
  pair.unit=sample.unit;

  if (!trial || trial.inputDigest!==inputDigest || trial.position!==position ||
      trial.nodeId!==node.nodeId || trial.groupId!==row.groupId || trial.graphId!==row.graphId ||
      trial.version!==row.latestVersion || !trial.version || trial.version===row.version ||
      identity(trial.runScope)===row.runScope || identity(trial.operationId)===row.operationId ||
      trial.unit!==sample.unit || !decimal(trial.value)) return pair;

  pair.candidate=trial.value;
  pair.scope=trial.runScope;
  pair.operation=trial.operationId;
  const complete=memberCoverage(row).complete && row.calculation==='NORMAL' &&
    row.commit==='COMMITTED' && node.state==='NORMAL' && sample.coverage==='COMPLETE' &&
    trial.coverage==='COMPLETE' && trial.truncated===false && trial.externalWrites===0 &&
    trial.phase==='COMPLETED' && trial.releaseState==='RELEASED';
  if (complete) {
    // 当前节点每个输入位置只预期一个标量，未收到比较结论不能按相同显示值判定通过。
    pair.status=assertionVerdict({expectedOccurrences:1,observedOccurrences:trial.occurrences,
      status:trial.assertionStatus},complete);
    if (sample.value!==trial.value) pair.status='FAILED';
  }
  return pair;
}

export function comparePairs(pairs,limited) {
  if (pairs.some(p=>p.status==='FAILED')) return 'FAILED';
  if (limited||pairs.length<2||pairs.some((p,i)=>p.status!=='PASSED'||
      p.scope!==pairs[0].scope||p.operation!==pairs[0].operation||p.unit!==pairs[0].unit||
      (i>0&&revision(p.position)!==revision(pairs[i-1].position)+1n))) return 'INCONCLUSIVE';
  return 'PASSED';
}
