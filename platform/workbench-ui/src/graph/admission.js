import {reasons} from './outputs/point-dependencies.js';
import {operatorType,reviewOutputs} from './outputs/output-model.js';
import {configForPage} from './configuration-wire.js';
import {fieldReferences} from './graph-editor.js';

// 保存后授权仍可能变化。按画布同一套映射规则复核所有目标，单个分支失权即阻断整图。
export function checkTargets(spaceId,draft,analysis,targets){
  const {graph,editor}=draft;
  const first=graph.nodes.find(node=>node.operatorType===operatorType);
  const {ruleVersion,target}=configForPage(first.configJson);
  const objectId=targets.find(t=>t.id===target)?.objectId;
  const references=Object.create(null);
  for(const ref of fieldReferences(draft)){
    (references[ref.target]??=[]).push({path:ref.fieldId,key:ref.key});
  }
  const {rows}=reviewOutputs({graph,spaceId,objectId,ruleVersion,analysis,targets,references,
    intents:editor.pointIntents});
  const blocked=rows.filter(row=>row.issues.length);
  if(blocked.length)return {code:'TARGET_SCOPE_DENIED',nodeIds:blocked.map(row=>row.node.nodeId),
    detail:blocked[0].issues[0]};
  return null;
}

const messages={
  PLAN_MISMATCH:'控制服务无法核准这份计划，请确认已部署对应的规则执行能力。',
  PUBLISHABLE:'发布检查通过，尚未发布。',STARTABLE:'启动检查通过，尚未启动。',
  MEMBERS_CHANGED:'成员范围已变化，请重新选点并保存计划后重新确认。',
  SNAPSHOT_MISMATCH:'测点绑定已变化，请重新选点并重新确认。',BINDING_MISSING:'请先补齐缺失绑定，重新确认范围。',
  SCOPE_DENIED:'当前用户或 Worker 失权，请核对空间授权。',SDK_MISMATCH:'Worker SDK 版本不匹配。',
  CAPABILITY_MISSING:'Worker 能力不足，无法执行标出的节点。',WAITING_CAPACITY:'等待资源，空位可用后请重新检查。',
  TARGET_SCOPE_DENIED:'目标授权已失效，请核对绑定修订。',GRAPH_PLAN_CHANGED:'包版本或执行许可已变化，请重新编译。',
  GRAPH_REVISION_CONFLICT:'规则修订已变化，请重新打开。',WORKER_PREPARATION_DISABLED:'未启用 Worker，无法检查启动条件。'
};

export function admissionMessage(code){
  if(Object.hasOwn(messages,code))return messages[code];
  if(Object.hasOwn(reasons,code))return reasons[code];
  return '无法确认准入，请核对控制服务和计划支持范围后重试。';
}
