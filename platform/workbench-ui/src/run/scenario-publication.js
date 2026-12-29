import {readSampling} from './sampling-publication.js';
import {sameDocument} from '../graph/graph-editor.js';
import {readPanel} from '../graph/outputs/scenario-targets.js';
import {validAttachment} from '../graph/scenario-plan.js';
import {alarmAttachment} from '../graph/alarm/delivery.js';
import {configForPage} from '../graph/configuration-wire.js';
import {identity,revision} from '../preview/wire-values.js';
import {admissionMessage} from '../graph/admission.js';

const hints={
  GRAPH_PLAN_NOT_VALID:'原修订缺少受管场景证明，请核对来源后重新建图并保存。',
  GRAPH_READBACK_MISMATCH:'原修订与当前画布不一致，请重新打开规则。',
  SCENARIO_PUBLICATION_MISMATCH:'请核对末端输出、定稿映射和获批的目标修订。',
  SCENARIO_TRIAL_PLAN_CHANGED:'原修订的来源、目标或时间依据已变化，请重查授权并保存新修订。',
  SAMPLING_PLAN_NOT_VALID:'未取得完整的带目标计划，请检查输入快照、末端映射及包许可。',
  SAMPLING_CAPACITY_REQUIRED:'控制端尚未提供分区容量与恢复能力。',
  ALARM_DELIVERY_RUNTIME_UNAVAILABLE:'当前运行端尚不支持告警 HTTP 旁路。原目标已保留，不会自动改成审计。',
  CHANNEL_APPROVAL_REQUIRED:'请核对本次运行的来源与通道授权。',
  RUN_PREPARATION_REQUIRED:'请核对原运行、固定会话和受管启动授权。',
  CHANNEL_RESULT_UNKNOWN:'通道结果未知，请只查原通道。',
  CHANNEL_NOT_OBSERVED:'暂未观察到通道结果，请保留原请求号。',
  RESPONSE_INVALID:'返回的版本或运行依据与本次请求不一致，请重新核对。'
};

export function scenarioError(error){
  const code=/^[A-Z][A-Z0-9_]{0,63}$/.test(error?.code)?error.code:'RESULT_UNKNOWN';
  const message=code.endsWith('_PUBLICATION_DENIED')?'该原修订缺少有效发布许可，请核对机组、图号与修订。':
    [401,403].includes(error?.status)?'没有核对该运行的权限，请检查当前空间及主体。':
    hints[code]??admissionMessage(code);
  return message+' · '+code;
}

// 编辑预检不能授权发布。这里只检查原图可表达的范围，批准和冻结计划均由工作台重新生成。
export function scenarioBlock(state){
  const {draft,scenario,analysis}=state;
  const {graph,editor}=draft,scope=editor.scenarioPlan;
  const {kind}=scope.selection;
  if(state.conflict||state.error)return '请先核对原修订与保存结果。';
  if(state.dirty||draft.revision==='0')return '请先保存当前画布。';
  if(!state.analysisCurrent||analysis?.status!=='PARTIAL'||analysis.plan||scenario?.status!=='PRECHECKED'||
     scenario.kind!==kind||scenario.editSequence!==scope.editSequence||scenario.bindingDigest!==scope.bindingDigest)
    return '请先通过当前机组和原修订的场景预检。';
  if(kind==='PRESSURE'||kind==='REALTIME'){
    try{
      const panel=readPanel(editor);
      if(!panel?.selections.length||panel.selections.some(s=>s.stage!=='FINAL_ONLY'))
        return '请在输出页应用同组目标和仅定稿映射，再保存修订。';
    }catch{return '目标与保存映射不同，请在输出页重新核对。';}
  }else{
    if(!validAttachment(kind,graph,scope)||kind==='ALARM'&&!alarmAttachment(graph,scope))
      return '请重新选择机组并生成带受信来源和完整连线的场景图。';
    // 只接受上面已核对原事件和目录引用的成对绑定，旧面板的目标意图不产生外发权限。
    if(graph.alarmDelivery&&kind!=='ALARM')return '请核对告警目标与场景类型。';
    if(kind!=='POWER'&&!graph.alarmDelivery&&scope.targets.length)
      return '当前终点只支持审计，请先核对并移除旧输出意图。';
    if(kind==='WINDOW'){
      try{
        if(graph.nodes.some(n=>n.nodeId!=='source'&&configForPage(n.configJson).policy!=='TIMELY'))
          return '正式同窗均温要求两个节点均为及时策略，请核对并保存。';
      }catch{return '请检查同窗配置和时间策略。';}
    }
  }
  return '';
}

export function outputLabel(draft){
  const {targets,selection}=draft.editor.scenarioPlan;
  const delivery=draft.graph.alarmDelivery;
  if(delivery)return '告警 HTTP · '+delivery.targetId+' R'+delivery.bindingRevision+' · 计数审计';
  if(!targets.length&&['PRESSURE','REALTIME'].includes(selection.kind))return '尚未选择目标';
  if(!targets.length||['WINDOW','ALARM'].includes(selection.kind))return '仅审计，不外发';
  return (selection.kind==='POWER'?'HTTP · ':'')+targets.map(t=>t.id+' R'+t.bindingRevision).join('、');
}

// 来源对照仅使用已核权的选点投影，不持有原始样本，也不向其他图传播绑定或授权。
export function sourceLabel(space,projection){
  if(projection?.status!=='PRECHECKED'||!projection.points.length)return '';
  const sources=new Set();
  try{
    for(const {stream} of projection.points){
      if(stream.spaceId!==space)return '';
      revision(stream.streamRevision);
      revision(stream.parserRevision);
      sources.add(identity(stream.sourceInstanceId)+' / '+identity(stream.streamId)+
        ' R'+stream.streamRevision+' · 解析 R'+stream.parserRevision);
    }
  }catch{return '';}
  return sources.size===1?[...sources][0]:'';
}

// 指定修订与当前画布原文匹配后，只取正式候选。预检摘要、通用分析和试算证据都不进入命令。
export async function readCandidate(api,draft,signal){
  const {graphId,revision,editor}=draft;
  const saved=await api.get(graphId,revision);
  if(signal.aborted||saved.analysis.status!=='PARTIAL'||saved.title!==draft.title||
     !sameDocument(saved.graph,draft.graph)||!sameDocument(saved.editor,editor))
    throw Object.assign(new Error(),{code:'GRAPH_READBACK_MISMATCH'});
  const result=await readSampling(api,graphId,revision,null,signal);
  const {status,published,running}=result;
  const {selection,targets}=editor.scenarioPlan;
  const expected=targets.map(t=>t.id+' R'+t.bindingRevision).sort();
  // 通用复核记录不能替代场景准入。审计图允许空目标，点和 HTTP 目标必须逐项匹配原号原版。
  for(const version of [published&&status.published,running&&status.run]){
    if(!version)continue;
    if(version.groupId!==selection.groupId||!sameDocument([...version.targets].sort(),expected))
      throw Object.assign(new Error(),{code:'RESPONSE_INVALID'});
  }
  if(Object.hasOwn(status,'releaseReview'))throw Object.assign(new Error(),{code:'PLAN_MISMATCH'});
  return result;
}
