import {identity, revision} from '../preview/wire-values.js';

const digest = /^sha256:[0-9a-f]{64}$/;
function check(condition) {
  if (!condition) throw new Error('RESPONSE_INVALID');
}
function view(row, expected) {
  for (const key of ['sessionId','requestId','graphId','phase']) identity(row[key]);
  revision(row.graphRevision);
  if (row.selectedNodeId != null) identity(row.selectedNodeId);
  if (row.originalPlanFingerprint != null) check(digest.test(row.originalPlanFingerprint));
  for (const key of ['snapshotDigest','planFingerprint','fixtureDigest','specDigest']) check(digest.test(row[key]));
  for (const key of ['operationId','runScope','waitReason','releaseState']) if (row[key] != null) identity(row[key]);
  for (const key of ['version','driverCursor']) check(Number.isSafeInteger(row[key]) && row[key] >= 0);
  for (const [key,value] of Object.entries(expected)) check(row[key] === value);
  return row;
}
function originalBinding(session) {
  const {sessionId,requestId,graphId,graphRevision,planFingerprint,snapshotDigest,fixtureDigest,specDigest,selectedNodeId,
    originalPlanFingerprint} = session;
  return {sessionId,requestId,graphId,graphRevision,planFingerprint,snapshotDigest,fixtureDigest,specDigest,selectedNodeId,originalPlanFingerprint};
}

/** 操作回执必须指向提交时的会话。报告和原始样本分开读取，后者须经服务端独立授权。 */
export class DebugApi {
  constructor(client, space) {
    this.client = client;
    this.base = '/api/workbench/spaces/' + identity(space);
  }
  path(id, byRequest = false) {
    return this.base + (byRequest ? '/debug-requests/' : '/debug-sessions/') + identity(id);
  }
  create(id, spec) {
    const expected = {requestId:id,graphId:spec.graphId,graphRevision:spec.graphRevision};
    if (spec.nodeSample) {
      Object.assign(expected,{selectedNodeId:spec.selectedNodeId,snapshotDigest:spec.nodeSample.snapshotDigest,
        originalPlanFingerprint:spec.planFingerprint});
    } else Object.assign(expected,{planFingerprint:spec.planFingerprint});
    // 包装图需要远程发现、规划及用途核实，沿用图保存请求的观察时长。
    const work = spec.nodeSample
      ? this.client.call(this.path(id,true),'POST',spec,undefined,{timeoutMillis:110000})
      : this.client.call(this.path(id,true),'POST',spec);
    return this.client.checked(work,row=>view(row,expected));
  }
  lookup(id, byRequest) {
    return this.client.checked(this.client.call(this.path(id,byRequest)),row =>
      view(row,byRequest ? {requestId:id} : {sessionId:id}));
  }
  action(session, action, command) {
    if (!['advance','cancel'].includes(action)) throw new Error('INVALID_DEBUG_ACTION');
    return this.client.checked(this.client.call(this.path(session.sessionId)+'/'+action,'POST',command,undefined,{timeoutMillis:90000}),
      row => view(row,originalBinding(session)));
  }
  report(session) {
    return this.client.checked(this.client.call(this.path(session.sessionId)+'/report'), row => {
      view(row.session,originalBinding(session));
      for (const key of ['execution','assertionStatus','businessCompleteness','captureCompleteness']) identity(row[key]);
      check(Number.isSafeInteger(row.totalEffects) && row.totalEffects >= 0 && typeof row.truncated === 'boolean');
      for (const key of ['assertions','effects','limitations']) check(Array.isArray(row[key]));
      check(row.effects.length <= row.totalEffects && row.effects.length <= 100 && row.assertions.length <= 128);
      for (const result of row.assertions) {
        for (const key of ['recordKind','entity','field','status']) identity(result[key]);
        check(Number.isSafeInteger(result.expectedOccurrences) && result.expectedOccurrences >= 0);
        check(result.observedOccurrences == null || (Number.isSafeInteger(result.observedOccurrences) && result.observedOccurrences >= 0));
      }
      check(row.limitations.every(item => typeof item === 'string'));
      return row;
    });
  }
  inputs(session) {
    return this.client.checked(this.client.call(this.path(session.sessionId)+'/inputs'), row => {
      check(row.graphId === session.graphId && row.graphRevision === session.graphRevision
        && row.planFingerprint === (row.nodeSample ? session.originalPlanFingerprint : session.planFingerprint)
        && (!row.nodeSample || row.selectedNodeId===session.selectedNodeId && row.nodeSample.snapshotDigest===session.snapshotDigest)
        && Array.isArray(row.fixture?.steps));
      return row;
    });
  }
}
