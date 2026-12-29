import {exactFields,identity,revision} from '../preview/wire-values.js';
import {declarations} from '../api/scenario-api.js';

function check(ok) {
  if (!ok) throw new Error('TEMPLATE_REVIEW_INVALID');
}

function sameRevision(row, target) {
  return row.spaceId === target.spaceId && row.graphId === target.graphId &&
    row.graphRevision === target.graphRevision && row.planFingerprint === target.planFingerprint;
}
const sourceFields = ['spaceId','graphId','graphRevision','planFingerprint'];

// 必须是同空间、同图、同修订和同一计划的整图试算。旧均温逐条明细和单节点报告都没有完整证据。
export function reviewBlocker(row, target) {
  exactFields(row, [...sourceFields,'reviewId','canCreate','validation','trial','sanitized','rebuildable',
    'inputs','parameters','outputs']);
  if (!sameRevision(row,target)) return '规则或计划已变化，请重新校验并试算。';
  if (row.canCreate !== true) return '当前账户无权创建模板草稿。';
  if (row.validation !== 'VALID') return '此修订尚未通过规则校验。';
  const trial = row.trial;
  if (!trial) return '缺少当前修订的隔离试算报告。';
  exactFields(trial, [...sourceFields,'reportId','scope','execution','assertions','coverage','isolation']);
  if (!sameRevision(trial,target)) return '试算报告已过期，请对当前修订重新试算。';
  if (trial.scope !== 'WHOLE_GRAPH' || trial.coverage !== 'COMPLETE') return '试算未覆盖整图，不能另存。';
  if (trial.execution !== 'SUCCEEDED' || trial.isolation !== 'SIMULATED_ONLY') return '缺少隔离执行成功的证据。';
  if (trial.assertions !== 'PASSED') return '试算业务断言未通过或缺少预期。';
  if (row.sanitized !== true || row.rebuildable !== true) return '尚未确认现场信息已移除且可重建草稿。';
  identity(row.reviewId);
  identity(trial.reportId);
  declarations(row);
  return '';
}

export function readReview(client, target) {
  const {spaceId,graphId,graphRevision,planFingerprint} = target;
  revision(graphRevision);
  check(/^sha256:[0-9a-f]{64}$/.test(planFingerprint));
  const path = '/api/workbench/spaces/' + identity(spaceId) + '/graphs/' + identity(graphId) +
    '/revisions/' + graphRevision + '/scenario-template-review';
  return client.checked(client.call(path), row => {
    const blocker = reviewBlocker(row,target);
    return blocker ? {blocker} : {review:row};
  });
}

// 服务端按审阅身份重建模板。写入只传引用，禁止把本地配置、样本、授权或运行上下文复制进模板。
export function templateDraftRequest(requestId, name, target, review) {
  check(!reviewBlocker(review,target));
  check(typeof name === 'string' && name.trim() && name.trim().length <= 256);
  const {graphId,graphRevision,planFingerprint} = target;
  return Object.freeze({requestId:identity(requestId), name:name.trim(), graphId,graphRevision,planFingerprint,
    reviewId:review.reviewId, reportId:review.trial.reportId});
}

export function writeTemplateDraft(client, space, input, checking) {
  const base = '/api/workbench/spaces/' + identity(space);
  const call = checking
    ? client.call(base + '/scenario-template-draft-requests/' + identity(input.requestId))
    : client.call(base + '/scenario-template-drafts', 'POST', input);
  return client.checked(call, row => {
    exactFields(row, [...sourceFields,'requestId','reviewId','reportId','templateId','revision','state']);
    check(sameRevision(row,{...input,spaceId:space}) && row.requestId === input.requestId &&
      row.reviewId === input.reviewId && row.reportId === input.reportId && row.state === 'DRAFT');
    identity(row.templateId);
    check(row.revision === '0');
    return row;
  });
}

// 首次发布只允许把这张草稿登记为新目录项。原图、报告与现场绑定都不进入发布请求。
export function publishNewTemplate(client, space, draft, requestId, checking) {
  check(draft.spaceId === space && draft.state === 'DRAFT' && draft.revision === '0');
  const base = '/api/workbench/spaces/' + identity(space);
  const templateId = identity(draft.templateId);
  identity(requestId);
  const call = checking
    ? client.call(base + '/scenario-publish-requests/' + requestId)
    : client.call(base + '/scenario-template-drafts/' + templateId + '/publish', 'POST',
      {requestId,templateId,currentRevision:draft.revision});
  return client.checked(call, row => {
    exactFields(row, ['spaceId','requestId','templateId','revision','state']);
    check(row.spaceId === space && row.requestId === requestId && row.templateId === templateId &&
      row.state === 'ACTIVE' && row.revision === '1');
    return row;
  });
}
