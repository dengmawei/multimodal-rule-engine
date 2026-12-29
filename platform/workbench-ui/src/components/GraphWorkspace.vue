<script setup>
import {checkpoint,localDraft,differences} from '../graph/local-draft.js';
import RevisionDiff from '../shared/RevisionDiff.vue';
import GraphCanvas from '../graph/GraphCanvas.vue';
import PointLifecycle from '../graph/PointLifecycle.vue';
import ScenarioLifecycle from '../graph/ScenarioLifecycle.vue';
import PointPreflight from '../graph/outputs/PointPreflight.vue';
import PointPreview from '../graph/PointPreview.vue';
import SamplingTrial from '../graph/SamplingTrial.vue';
import TemplateDraft from '../graph/TemplateDraft.vue';
import ScenarioForm from '../graph/ScenarioForm.vue';
import {powerAttachment,rebindPower} from '../graph/energy/power-target.js';
import {alarmAttachment,managedAlarm,rebindAlarm} from '../graph/alarm/delivery.js';
import {numberedChange,patchConfigs,strictNodes,checkStrict,managedSource,scenarioWire} from '../graph/scenario-plan.js';
import RuleForm from '../graph/RuleForm.vue';
import BranchTimeForm from '../graph/BranchTimeForm.vue';
import PointPorts from '../graph/PointPorts.vue';
import {downstream,inheritedUnits,pageConfig,pointConfig,portLabel,portUnit,reviewGraph,strictChangeError} from '../graph/graph-review.js';
import {timeError} from '../graph/branch-time.js';
import TemperatureSample from '../graph/TemperatureSample.vue';
import {validStudy} from '../graph/alarm/study.js';
import {changeChainIssues} from '../graph/alarm/change-chain.js';
import {alarmRepair} from '../graph/alarm/scenario.js';
import PointPicker from '../graph/PointPicker.vue';
import {configForPage} from '../graph/configuration-wire.js';
import {kindLabel,portDecision,resolvedNode,sameEnd} from '../graph/port-contract.js';
import PortSummary from '../catalog/PortSummary.vue';
import {recommendations,sampleNodes} from '../graph/temperature.js';
import SignalIcon from './SignalIcon.vue';
import {sourceKey,upstreamFields,matchingParameters,draftRevision,fieldChange,changeValidity as validityPatch} from '../graph/form-model.js';
import {computed,nextTick,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {GraphApi} from '../api/graph-api.js';
import {GraphEditor,fieldReferences,withReferences} from '../graph/graph-editor.js';
import {canonicalWireValue,identity} from '../preview/wire-values.js';
import {snapshotRef} from '../assets/model.js';
import {streamRef} from '../acquisition/stream.js';
import {mismatch,restriction,sameBinding,verifyReference} from '../catalog/package-reference.js';
import GraphNodeConfig from './GraphNodeConfig.vue';
import {defineAsyncComponent} from 'vue';
import {operatorType as outputType} from '../graph/outputs/output-model.js';
const CanvasOutputs=defineAsyncComponent(()=>import('../graph/outputs/CanvasOutputs.vue'));
const CanvasTrial=defineAsyncComponent(()=>import('../preview/CanvasTrial.vue'));
const AlarmPanel=defineAsyncComponent(()=>import('../graph/alarm/AlarmPanel.vue'));
const ScenarioOutputs=defineAsyncComponent(()=>import('../graph/outputs/ScenarioOutputs.vue'));
const PressureBatch=defineAsyncComponent(()=>import('../graph/batch/PressureBatch.vue'));
const TemplateUpgrade=defineAsyncComponent(()=>import('../graph/batch/TemplateUpgrade.vue'));
const outputsOpen=ref(false);
const EnergyReview=defineAsyncComponent(()=>import('../graph/energy/EnergyReview.vue'));
const EnergyNode=defineAsyncComponent(()=>import('../graph/energy/EnergyNode.vue'));
const energyOpen=ref(false);
import SavedContractReport from './SavedContractReport.vue';
import ObjectList from '../shared/ObjectList.vue';
import {readFailure} from '../shared/interaction.js';
import DiagnosticList from '../shared/DiagnosticList.vue';
import {firstProblem,graphDiagnostics} from '../graph/diagnostics.js';

/** @typedef {{operationId:string,packageDigest:string,operatorType:string,catalogGeneration:string,packageId:string,packageVersion:string,displayName?:string,state:string,selection?:string}} CatalogItem */
const props=defineProps({access:Object,target:Object,view:String,moreAvailable:Boolean,client:{type:Object,required:true},space:{type:String,required:true},
  catalog:{type:/** @type {import('vue').PropType<CatalogItem[]>} */(Array),required:true},
  pluginOrigin:{type:String,required:true},active:{type:Boolean,required:true}});
const emit=defineEmits(['run-saved','debug-saved','catalog','import','more','references','locate','repair','visit','denied','scenarios']);
const api=new GraphApi(props.client,props.space);
const editor=new GraphEditor(api,value=>state.value=value);
const state=shallowRef(editor.state),draft=computed(()=>state.value.draft),graph=computed(()=>draft.value?.graph);
// 核对沿用当前画布定位，离开或切换修订时不保留资源与试算。
watch([()=>props.active,()=>props.target,()=>draft.value?.graphId,()=>draft.value?.revision],()=>{
  energyOpen.value=false;
});
const packages=computed(()=>props.catalog.filter(item=>!restriction(item)));
const checking=ref(false);
let navigation=0;
const canReference=computed(()=>writable.value&&!checking.value);
const packageKey=item=>[item.operationId,item.packageDigest,item.catalogGeneration].join('/');
const newTitle=ref(''),lookup=ref(''),requestId=ref(''),localError=ref(''),selected=ref(''),pendingPort=shallowRef(null);
const manualPort=ref(''),replacement=ref(''),canvas=ref(null),config=ref(null);

const search=ref(''),directory=ref([]),after=ref(null),listing=ref(false),listPhase=ref('READY');
const offered=shallowRef(null),hint=ref(''),history=[],future=[];
const cache=localDraft(props.client,props.space,props.access.actorId);
const recovery=shallowRef(null),storageError=ref(false);
const writable=computed(()=>props.access?.graphWrite===true&&!recovery.value);
if(props.access.graphWrite)try{recovery.value=cache.read();}catch{storageError.value=true;}
function discardCopy(){
  try{cache.write(null);recovery.value=null;storageError.value=false;}
  catch{storageError.value=true;}
}
async function recover(){
  const copy=recovery.value;
  await editor.restoreLocal(copy);
  if(draft.value!==copy.draft)return;
  recovery.value=null;
  resetEditing();
  const target=props.target;
  if(target.graph===copy.draft.graphId&&target.revision===copy.draft.revision&&target.node){
    await nextTick();
    canvas.value?.locate(target.node);
  }
  if(!state.value.conflict&&!state.value.saving)schedulePreview();
}
watch(state,(current,previous)=>{
  if(!writable.value)return;
  if(current.draft===previous.draft&&current.saving===previous.saving)return;
  try{cache.write(checkpoint(current));storageError.value=false;}
  catch{storageError.value=true;}
},{flush:'sync'});
const matches=(values,term)=>values.join(' ').toLowerCase().includes(term.trim().toLowerCase());
// 目录按精确绑定说明当前画布上的用法，不能把一个节点的单位或时间能力推广到同名包。
const inputUnits=computed(()=>new Map((graph.value?.nodes??[]).map(n=>[n.nodeId,
  currentAnalysis.value?inheritedUnits(graph.value,n,currentAnalysis.value):new Map()])));
const unitOf=(node,port)=>portUnit(port)||(port.direction==='INPUT'?inputUnits.value.get(node.nodeId)?.get(port.portId):'');
const usage=computed(()=>{
  const result=new Map();
  for(const node of graph.value?.nodes??[]){
    const row=resolvedNode(node,currentAnalysis.value);
    if(!row)continue;
    const labels=row.ports.map(p=>[p.direction==='INPUT'?'输入':'输出',portLabel(node,p,row),unitOf(node,p)].filter(Boolean).join(' '));
    if(row.branchTime)labels.push('分支时间');
    result.set(node,[...new Set(labels)].join(' · '));
  }
  return result;
});
const packageUsage=item=>Array.from(usage.value).filter(([node])=>sameBinding(node,item)).map(([,text])=>text).join(' / ');
const visiblePackages=computed(()=>packages.value.filter(item=>matches([item.displayName,item.operatorType,item.packageId,
  item.packageVersion,item.packageDigest,packageUsage(item)],search.value)));
const ruleChoices=computed(()=>directory.value.map(row=>({
  id:row.graphId,revision:row.revision,label:row.title,data:row
})));
const sources=computed(()=>selected.value&&graph.value&&state.value.analysisCurrent
  ?upstreamFields(graph.value,state.value.analysis,selected.value).map(f=>({...f,source:titleOf(f.node)})):[]);
const inherited=computed(()=>fieldReferences(draft.value).filter(ref=>ref.target===selected.value));
const sourceKeys=computed(()=>new Set(sources.value.map(sourceKey)));
const outputs=computed(()=>selectedNode.value&&state.value.analysisCurrent
  ?(analysisNode(selectedNode.value)?.ports??[]).filter(p=>p.direction==='OUTPUT')
    .flatMap(p=>(p.fields??[]).map(field=>({...field,port:p.portId}))):[]);
const hasPlan=computed(()=>!state.value.conflict&&!state.value.dirty&&state.value.analysisCurrent&&
  !review.value.issues.length&&state.value.analysis?.status==='VALID'&&state.value.analysis.plan);
const pointDecision=shallowRef(null);
const resultRule=computed(()=>graph.value?.nodes.some(node=>node.operatorType===outputType));
const needsPointCheck=computed(()=>graph.value?.nodes.some(node=>{
  if(node.operatorType!==outputType)return false;
  try{return configForPage(node.configJson).kind==='POINT';}catch{return true;}
}));
const pointReady=computed(()=>!needsPointCheck.value||(props.active&&!!hasPlan.value&&
  pointDecision.value?.draft===draft.value&&pointDecision.value.fingerprint===hasPlan.value.planFingerprint));
const canUndo=ref(false),canRedo=ref(false);
const referenceId=ref(''),reference=shallowRef(null),readingReference=ref(false),referenceError=ref('');
const switcher=ref(false), zoom=ref(1);
let previewTimer;
async function listRules(append=false){
  if(listing.value)return;
  const page=navigation;
  listing.value=true;listPhase.value='LOADING';
  try{
    const result=await api.directory(append?after.value:null);
    if(page!==navigation)return;
    directory.value=append?[...directory.value,...result.items]:result.items;
    after.value=result.nextAfter;
    listPhase.value='READY';
  }catch(error){
    if(page!==navigation)return;
    listPhase.value=readFailure(error);
    if(listPhase.value==='DENIED'){directory.value=[];after.value=null;}
  }
  finally{if(page===navigation)listing.value=false;}
}
function offer(item,configJson){
  offered.value={item,configJson};
}
async function applyOffer(){
  const request=offered.value;
  if(!request)return;
  if(await add(request.item,null,request.configJson,request))offered.value=null;
}
const availableRules=computed(()=>directory.value.filter(row=>row.analysisState==='VALID'&&row.graphId!==draft.value?.graphId));
const suggested=computed(()=>reference.value&&graph.value?matchingParameters(graph.value,reference.value):[]);
const nodeIssues=node=>findings.value.filter(issue=>issue.nodeId===node.nodeId&&issue.severity==='ERROR');
const approvalNeeded=computed(()=>state.value.analysisCurrent&&state.value.analysis?.diagnostics.some(i=>i.code==='NODE_EXECUTION_EVIDENCE_REQUIRED'));
let referenceTicket=0;
async function inspectReference(){
  const ticket=++referenceTicket;
  reference.value=null;referenceError.value='';readingReference.value=!!referenceId.value;
  if(!referenceId.value)return;
  try{
    const result=await api.get(referenceId.value);
    if(ticket!==referenceTicket)return;
    if(result.analysis.status!=='VALID')throw new Error();
    reference.value=result;
  }catch{
    if(ticket===referenceTicket)referenceError.value='未能读取有效的参考规则，请重新选择。';
  }finally{if(ticket===referenceTicket)readingReference.value=false;}
}
function reuseParameters(){
  if(!suggested.value.length||!writable.value)return;
  const updates=new Map(suggested.value.map(x=>[x.node.nodeId,x.configJson]));
  if(!changeGraph({nodes:graph.value.nodes.map(node=>updates.has(node.nodeId)
    ?{...node,configJson:updates.get(node.nodeId)}:node)}))return;
  reference.value=null;referenceId.value='';
  hint.value='已复用 '+updates.size+' 个节点的参数，正在按当前规则重新校验。';
}
function schedulePreview(delay=650){
  clearTimeout(previewTimer);
  if(!writable.value||!props.active||state.value.conflict)return;
  previewTimer=setTimeout(()=>{if(!state.value.pending&&!state.value.saving&&!state.value.analyzing)void editor.preview();},delay);
}
function syncHistory(){
  canUndo.value=history.length>0;canRedo.value=future.length>0;
}
const scenarioBusy=ref(false);
// 仅在本空间画布内跨图对照来源，换会话即清除，不写入草稿。
const sourceReference=ref('');
const visibleError=computed(()=>['POWER_TARGET_UNAPPROVED','POWER_TARGET_VERSION_CHANGED','POWER_BINDING_CHANGED',
  'ALARM_TARGET_UNAPPROVED','ALARM_TARGET_VERSION_CHANGED','ALARM_BINDING_CHANGED']
  .includes(localError.value)?localError.value:state.value.error||localError.value);
const canPlan=computed(()=>writable.value&&props.active&&!state.value.pending&&!state.value.conflict&&!state.value.saving);

// 生成表单和切换完整策略都先校验候选原文。只有当前草稿、目录和授权仍匹配，才进入同一条撤销历史。
async function scenarioChange(request=null,changes=null,retarget=false){
  if(changes&&Object.hasOwn(changes,'source')&&fromService({nodeId:'source'}))return;
  if(!canPlan.value||scenarioBusy.value||state.value.analyzing||request&&state.value.dirty&&!retarget)return;
  const snapshot=draft.value,page=navigation,analysis=currentAnalysis.value;
  const current=()=>canPlan.value&&draft.value===snapshot&&navigation===page&&analysis===currentAnalysis.value;
  scenarioBusy.value=true;localError.value='';
  try{
    let change;
    if(request){
      const items=Object.entries(request.packages).map(([operatorType,pin])=>
        packages.value.find(item=>sameBinding({...pin,operatorType},item)));
      if(items.some(item=>!item))throw new Error('未找到可用的精确算子包');
      if(!await confirmPackages(items)||!current())return;
      const result=await api.generate(snapshot.graphId,request);
      // 缺绑时服务仍可能返回不带来源的候选图。保留原画布与表单，避免用户必须先保存错误图才能修正。
      if(!result.change||result.diagnostics.some(d=>d.severity==='ERROR')){
        const details=result.diagnostics.map(d=>[diagnosticLabels[d.code],d.code,d.nodeId,d.portId,d.fieldPath]
          .filter(Boolean).join(' '));
        throw new Error('未替换画布，请核对机组 '+request.selection.groupId+' 的绑定和范围。'+details.join('、'));
      }
      if(request.selection.kind==='POWER'&&powerAttachment(snapshot.graph,snapshot.editor.scenarioPlan)&&
          !powerAttachment(result.change.graph,result.change.editor.scenarioPlan))throw new Error('POWER_BINDING_CHANGED');
      if(request.selection.kind==='ALARM'&&managedAlarm(snapshot.graph,snapshot.editor.scenarioPlan)&&
          !managedAlarm(result.change.graph,result.change.editor.scenarioPlan))throw new Error('ALARM_BINDING_CHANGED');
      const rebind=request.selection.kind==='ALARM'?rebindAlarm:rebindPower;
      change=retarget?rebind(snapshot,result.change):result.change;
    }else{
      change={graph:patchConfigs(snapshot.graph,changes)};
    }
    if(!current())return;
    if(strictNodes(change.graph).length){
      const candidate={...snapshot,...numberedChange(snapshot,change)};
      const result=await api.preview(snapshot.graphId,editor.input(candidate));
      if(!current())return;
      if(!checkStrict(change.graph,result.scenario)){
        const issue=result.analysis.diagnostics.find(row=>row.severity==='ERROR');
        throw new Error(['完整策略未获准，请核对可信进度',issue?.code,issue?.nodeId,issue?.fieldPath].join(' '));
      }
    }
    const scope=(change.editor??snapshot.editor).scenarioPlan;
    if(!current()||change.graph.nodes.some(n=>!managedSource(scope,n)&&!catalogBinding(n)))throw new Error('STALE_NODE_CONFIG');
    if(edit(change,true,true)){
      if(request){selected.value='';config.value?.close();pendingPort.value=null;}
      explicitPreview();
    }
  }catch(error){
    if(!current())return;
    localError.value=error.code??error.message;
    if(error.status===409&&!['POWER_TARGET_VERSION_CHANGED','ALARM_TARGET_VERSION_CHANGED'].includes(error.code))
      editor.publish({conflict:true,scenario:null,analysisCurrent:false});
  }finally{scenarioBusy.value=false;}
}
function windowPolicy(policy){
  void scenarioChange(null,{window:{policy},equal:{policy}});
}
// 目标编辑仅更新本次原稿的编辑意图，沿用公共撤销、序号和服务端重检。
function applyTargets({snapshot,analysis,editor}){
  if(managedAlarm(snapshot.graph,snapshot.editor.scenarioPlan)){
    localError.value='请通过重选告警目标同步变更告警事件和机组绑定。';return;
  }
  if(!canPlan.value||scenarioBusy.value||state.value.analyzing||!analysis||
      snapshot!==draft.value||analysis!==currentAnalysis.value){
    localError.value='STALE_NODE_CONFIG';return;
  }
  if(edit({editor}))explicitPreview();
}
function edit(change,preview=true,checked=false){
  if(!writable.value||!draft.value)return;
  const nextGraph=change.graph??graph.value;
  if(!checked&&graph.value.alarmDelivery&&(!nextGraph.alarmDelivery||
      !alarmAttachment(nextGraph,(change.editor??draft.value.editor).scenarioPlan))){
    localError.value='请通过重选告警目标或换组重建，保留原告警事件、映射和计数审计。';return;
  }
  if(!checked&&powerAttachment(graph.value,draft.value.editor.scenarioPlan)&&
      !powerAttachment(change.graph??graph.value,(change.editor??draft.value.editor).scenarioPlan)){
    localError.value='请通过重选功率终点或换组重建，保留来源连线及唯一终点。';return;
  }
  if(change.graph&&draft.value.editor.scenarioPlan&&!checked){
    for(const node of change.graph.nodes){
      const old=graph.value.nodes.find(n=>n.nodeId===node.nodeId);
      if(old!==node&&pageConfig(node)?.policy==='STRICT'&&(!sameBinding(node,old)||pageConfig(old)?.policy!=='STRICT')){
        localError.value='请从场景表单核对可信进度后再应用完整策略。';return;
      }
    }
  }
  const reason=change.graph&&strictChangeError(graph.value,change.graph,review.value.contexts);
  if(reason){localError.value=reason;return;}
  history.push(draft.value);
  if(history.length>40)history.shift();
  future.length=0;syncHistory();
  editor.edit(change);
  if(preview||!state.value.analysisCurrent)schedulePreview();
  return true;
}
function shortcut(event){
  if(!writable.value||!draft.value||event.target.closest('input,textarea,select,[contenteditable],[role=dialog]'))return;
  if((event.ctrlKey||event.metaKey)&&event.key.toLowerCase()==='z'){
    event.preventDefault();
    restore(!event.shiftKey);
  }
}
function restore(back){
  const from=back?history:future,to=back?future:history;
  if(!from.length||!draft.value||!writable.value)return;
  config.value?.close();
  const old=from.pop();
  to.push(draft.value);syncHistory();
  // 撤销只还原画布编辑内容，服务端修订和在途保存身份保持不变。
  editor.edit({title:old.title,graph:old.graph,editor:old.editor});
  pendingPort.value=null;localError.value='';
  if(!old.graph.nodes.some(node=>node.nodeId===selected.value))selected.value='';
  schedulePreview();
}
function locate(node){
  canvas.value?.locate(node.nodeId,node.focusPort);
}
function run(){
  if(!hasPlan.value||!pointReady.value)return;
  // 通用结果图必须经过独立发布和启动确认，不能交给样例启动入口。
  if(resultRule.value)return lifecycle.value?.open();
  emit('run-saved',{graphId:draft.value.graphId,graphRevision:draft.value.revision,planFingerprint:hasPlan.value.planFingerprint});
}
async function debugSaved(){
  const snapshot=draft.value;
  try{
    const report=await api.contractReport(snapshot.graphId,snapshot.revision);
    if(snapshot!==draft.value)return;
    if(report.planEvidence==='FROZEN_PLAN'&&report.planFingerprint===hasPlan.value?.planFingerprint)emit('debug-saved',report);
    else localError.value='当前修订未保留完整计划，请重新校验并保存。';
  }catch{if(snapshot===draft.value)localError.value='未能读取已保存的规则，请稍后重试。';}
}
function explicitPreview(){
  clearTimeout(previewTimer);void editor.preview();
}
function save(){
  clearTimeout(previewTimer);void editor.save();
}


const statusLabels={PARTIAL:'待补充',INVALID:'需修复',VALID:'校验通过',FAILED:'校验暂不可用'};
const diagnosticLabels={
  POWER_MINUTE_REQUIRED:'请核对一分钟积分周期、零偏移和来源授权的功率时效。',
  POWER_TARGET_UNAPPROVED:'功率终点未获准，请按当前机组重新选择 HTTP 目标。',
  ALARM_TARGET_UNAPPROVED:'告警目标未获准，请按当前机组重新选择 HTTP 目标。',
  ALARM_DELIVERY_CONTRACT_MISMATCH:'请核对持续告警的完整原事件字段和机组契约。',
  POWER_PACKAGE_MISMATCH:'请核对功率来源批准的积分包及代次。',
  SCENARIO_TRIAL_SOURCE_REQUIRED:'窗口缺少受信来源包，请核对来源授权后重建。',
  WINDOW_MISMATCH:'窗口统计与关联的定义不同，请核对两端参数。',
  SCENARIO_TRIAL_SOURCE_MISMATCH:'来源包或配置已变化，请重新核对机组和授权。',
  SCENARIO_TRIAL_PARTITIONS_REQUIRED:'审计终端已保留，尚需核对分区和隔离材料。',
  SCENARIO_TRIAL_CHAIN_UNSUPPORTED:'当前告警图缺少受信来源，无法核验整图试算。请保留映射和计数。',
  SCENARIO_TERMINAL_INVALID:'请核对场景审计终端，班报和日报各需一个终端。',
  POINT_MISSING:'成员缺少测点绑定，请核对点码或在业务资产中补绑。',
  POINT_TYPE_OR_UNIT_MISMATCH:'测点类型或单位不符，请按角色要求重选。',
  SAMPLING_SNAPSHOT_MISMATCH:'授权快照与成员或测点不符，请重新选择。',
  CALENDAR_VERSION_MISSING:'当前机组未取得已发布的日历，请先核对日历继承。',
  BRANCH_TIME_INVALID:'分支时间需核对',
  TRUSTED_PROGRESS_REQUIRED:'来源无法证明进度，请核对输入或改选按截止已收。',
  FIELD_REFERENCE_INVALID:'原字段或单位已变化，请重新选择。',
  POINT_ROLE_CHANGED:'测点已不可用或单位已变化，请重新选点。',
  PORT_CHANGED:'端口已变化，请核对原连线。',
  VALIDITY_INVALID:'有效期必须大于 0 秒。',
  VALIDITY_SCOPE_DENIED:'有效期超过样例授权上限 15 秒。',
  TARGET_SCOPE_DENIED:'无权向当前目标绑定修订发布结果。',
  INPUT_EVENT_INCOMPATIBLE:'输入事件不兼容，请检查上游是否提供所需字段或成员集合。',
  BINDING_MISSING:'机组成员缺少测点绑定。请补齐绑定后重新预览。',
  SNAPSHOT_MISMATCH:'资产快照已变化，请核对原修订后重新选点。',
  MEMBERS_CHANGED:'机组成员已变化，请核对成员配置和快照。',
  PLANNER_CALLBACK_FAILED:'算子解析失败，请核对参数与资源授权。',
  NODE_EXECUTION_EVIDENCE_REQUIRED:'此包与参数组合尚未获准运行。可复用已校验规则的参数，或联系管理员核对运行许可。',
  PLAN_NODE_PROOF_MISSING:'节点还没有完成解析，请先检查输入连线和配置。',
  NODE_RESOLUTION_UNAVAILABLE:'上游字段解析超时或不可用，稍后重新预览计划。',
  PLANNING_CONFIG_SCHEMA_REJECTED:'配置不符合算子要求，请打开参数设置，检查必填项和范围。',GRAPH_EMPTY:'请先添加算子。',INPUT_CARDINALITY:'缺少输入或连接数不符，请检查上游输出。',
  OUTPUT_CARDINALITY:'请检查此输出端口是否已连接所需下游。',BLOCKED_BY_UPSTREAM:'请先修复上游节点。',
  SOURCE_TERMINAL_PATH_REQUIRED:'请把来源、处理和输出节点连成完整数据流。',
  NODE_DISCOVERY_UNAVAILABLE:'节点暂时无法解析，请检查包状态并重试。',INPUT_FIELD_UNIT_MISMATCH:'输入字段单位不匹配，请检查来源单位或添加单位转换算子。',
  INPUT_FIELD_TYPE_MISMATCH:'输入字段类型不匹配，请检查字段类型或添加类型转换算子。',
  OUTPUT_FIELD_UNIT_MISMATCH:'算子输出的字段单位与端口契约不一致。',
  OUTPUT_FIELD_TYPE_MISMATCH:'算子输出的字段类型与端口契约不一致。',
  STAGE_POINT_EVENT_TIME_CONTRACT_UNSUPPORTED:'此输入要求毫秒精度的 eventTime 和追加事件，请检查上游端口契约。'};
const review=computed(()=>currentAnalysis.value?reviewGraph(graph.value,currentAnalysis.value,fieldReferences(draft.value))
  :{contexts:new Map(),issues:[]});
const findings=computed(()=>[...currentAnalysis.value?.diagnostics??[],...review.value.issues]);
const diagnostics=computed(()=>graph.value?graphDiagnostics(findings.value,graph.value,diagnosticLabels,titleOf):[]);
const firstIssue=computed(()=>graph.value&&firstProblem(diagnostics.value,graph.value));
const errorLabels={PREVIEW_UNAVAILABLE:'实时校验暂不可用。保留上次通过校验的端口和字段，请稍后重试。',GRAPH_REVISION_CONFLICT:'草稿已被更新。打开最新修订后再预览。',CAS_CONFLICT:'保存未提交，服务端已有更新的修订。',
  GRAPH_READBACK_MISMATCH:'保存修订与提交的场景内容不符，请重新打开原件核对。',
  POWER_TARGET_UNAPPROVED:'POWER_TARGET_UNAPPROVED · integral /targets 未获授权，请核对来源、机组和字段后重读 HTTP 目标。',
  POWER_TARGET_VERSION_CHANGED:'POWER_TARGET_VERSION_CHANGED · integral /targets 绑定修订已变化，请重读 HTTP 目标并选择当前版本。',
  POWER_BINDING_CHANGED:'原组绑定、来源或算子已变化，未替换终点。请核对当前修订与目录。',
  ALARM_TARGET_UNAPPROVED:'ALARM_TARGET_UNAPPROVED · sustained-alarm.out 未获授权，请核对机组、来源和原事件字段。',
  ALARM_TARGET_VERSION_CHANGED:'ALARM_TARGET_VERSION_CHANGED · sustained-alarm.out 目标修订已变化，请重读目录并选择当前版本。',
  ALARM_BINDING_CHANGED:'机组绑定、来源或算子已变化，未替换告警目标。请核对原图与目录。',
  ALARM_TARGET_MISMATCH:'ALARM_TARGET_MISMATCH · 请在告警场景表单重选目标，不能单独修改输出面板。',
  GRAPH_TARGET_STALE:'链接中的修订或节点已失效。请核对空间规则后重新选择。',
  FORBIDDEN:'当前账户无权查看此规则。',
  UNSAVED_GRAPH_CHANGES:'当前草稿有未保存修改。可先保存，或明确放弃修改后打开其他修订。',
  RESULT_UNKNOWN:'请求结果待确认。若存在原保存请求，请先查询原保存。',
  GRAPH_RESULT_UNKNOWN:'保存结果待确认。请先查询原保存。',
  GRAPH_ANALYSIS_UNAVAILABLE:'规划暂不可用。请查询原保存。',
  GRAPH_CONFIGURATION_NOT_ADMITTED:'本次配置未保存。当前编辑仍保留，可用校验预览定位需要修复的配置。',
  GRAPH_NOT_FOUND:'未找到此空间中的规则。',GRAPH_WRITE_FORBIDDEN:'当前账户没有图编辑权限。',
  GRAPH_SAVE_NOT_FOUND:'当前未查到原保存。请稍后继续查询原请求。',STALE_NODE_CONFIG:'节点配置或包绑定已改变，请重新打开配置。'};
const selectedNode=computed(()=>graph.value?.nodes.find(node=>node.nodeId===selected.value));
function titleOf(node){
  const name=props.catalog.find(item=>sameBinding(node,item))?.displayName||node.operatorType;
  const peers=graph.value?.nodes.filter(other=>(props.catalog.find(item=>sameBinding(other,item))?.displayName||other.operatorType)===name)??[];
  if(peers.length<2)return name;
  let length=6;
  while(length<node.nodeId.length&&peers.some(other=>other.nodeId!==node.nodeId
    &&other.nodeId.slice(0,length)===node.nodeId.slice(0,length)))length++;
  return name+' · '+node.nodeId.slice(0,length);
}
const fromService=node=>managedSource(draft.value?.editor.scenarioPlan,node);
const catalogBinding=node=>props.catalog.find(item=>sameBinding(node,item)&&item.state==='AVAILABLE'
  &&item.selection!=='PENDING_REVIEW');
const exactPackage=node=>!fromService(node)&&catalogBinding(node);
const analysisNode=node=>resolvedNode(node,state.value.analysis);

// 草稿协议仅保存摘要、类型、代次。精确命中过的版本在本次打开期间保留，刷新目录不能改写原引用。
const originals=new Map();
const originalKey=node=>[node.nodeId,node.packageDigest,node.catalogGeneration,node.operatorType].join('/');
watch([()=>draft.value?.graphId,graph,()=>props.catalog.slice()],([id],[previous])=>{
  if(id!==previous)originals.clear();
  for(const node of graph.value?.nodes??[]){
    const item=props.catalog.find(row=>sameBinding(node,row));
    const key=originalKey(node);
    if(item&&!originals.has(key))originals.set(key,item);
  }
},{flush:'sync'});
const references=computed(()=>(graph.value?.nodes??[]).map(node=>{
  const original=originals.get(originalKey(node))??node;
  const current=props.catalog.find(row=>row.packageDigest===node.packageDigest)
    ??props.catalog.find(row=>row.operationId===original.operationId);
  const analysis=state.value.analysisCurrent?analysisNode(node):null;
  const reason=mismatch(original,current);
  return {
    ...original,nodeId:node.nodeId,reason,
    validationAttempt:analysis?.validationAttempt,
    ports:analysis?.ports
  };
}));
function referenceTarget(nodeId){
  if(!graph.value?.nodes.some(row=>row.nodeId===nodeId))return;
  return {graph:draft.value.graphId,revision:draft.value.revision,node:nodeId};
}
function repairInput(node){
  try{
    const config=JSON.parse(node.configJson);
    const snapshot=snapshotRef(config.snapshot,props.space,identity(config.snapshot.groupId));
    const source=streamRef({...config,spaceId:props.space},props.space);
    emit('repair',{base:draft.value,nodeId:node.nodeId,snapshot,source,templatePointId:identity(config.templatePointId)});
  }catch{localError.value='请先核对输入节点的快照、测点和来源修订。';}
}
function invalidateInput(context){
  if(context.base!==draft.value)return;
  // 已落库的绑定变更无法通过返回键撤销。即使后续重读失败，也不能继续使用之前的分析结果。
  editor.discardPreview();
  editor.publish({analysisCurrent:false,analyzing:false});
}
const batchReady=computed(()=>writable.value&&!state.value.pending&&!state.value.saving&&
  !state.value.conflict&&!state.value.creating&&!checking.value);
function applyBatch({base,change}){
  if(!props.active||!batchReady.value||base!==draft.value)return;
  // 与画布共用编辑历史。方案随草稿保存，真实机组与补绑归资产服务，撤销编辑不回滚资产。
  edit(change);
}
const pointPreview=ref(null),lifecycle=ref(null),ruleForm=ref(null);
function recordTrial(summary){ruleForm.value?.record(summary);}
async function refreshAfterBinding(context){
  clearTimeout(previewTimer);
  const analysis=await editor.preview();
  await nextTick();
  // 预览验证原快照。仅对同一份已保存修订再核对当前成员，不能把编译成功视为准入通过。
  if(props.active&&context.base===draft.value&&analysis===state.value.analysis&&hasPlan.value){
    await pointPreview.value?.recheck();
  }
}
function finishRepair(context,change){
  // 任何本地编辑、重载或换稿都会替换草稿对象。迟到的返回不得重新打开或分析旧稿。
  if(context.base!==draft.value||selected.value!==context.nodeId)return {};
  if(change && change.groupId===context.snapshot.groupId){
    void refreshAfterBinding(context);
  }
  return {graph:draft.value.graphId,revision:draft.value.revision,node:context.nodeId};
}
const canSwitch=computed(()=>writable.value&&!state.value.dirty&&!state.value.saving&&!state.value.pending
  &&!state.value.creating&&!state.value.conflict&&!checking.value);
const sourceTarget=computed(()=>state.value.templateSource&&({
  scenario:state.value.templateSource.templateId,templateRevision:state.value.templateSource.templateRevision
}));
async function openInstance(receipt,current){
  if(!canSwitch.value||receipt.graphId===draft.value?.graphId)return false;
  await editor.load(receipt.graphId,{current,target:{
    revision:receipt.resultRevision,templateId:receipt.templateId,templateRevision:receipt.templateRevision
  }});
  return current()&&draft.value?.graphId===receipt.graphId&&!state.value.error;
}
defineExpose({
  recordTrial,
  canSwitch,sourceTarget,openInstance,
  offer,references,referenceTarget,
  locateNode:id=>canvas.value?.locate(id)??false,
  invalidateInput,finishRepair,
  currentGraph:computed(()=>draft.value?.graphId),
  currentRevision:computed(()=>draft.value?.revision),
  ruleTitle:computed(()=>draft.value?.title)
});

function changeGraph(change){return edit({graph:{...graph.value,...change}});}
function selection(node){
  if(selected.value!==node.nodeId){config.value?.close();replacement.value='';}
  selected.value=node.nodeId;
}
// 校验完成前允许切页、撤销或切换草稿。迟到的结果不能写入另一份草稿。
async function confirmPackages(items){
  if(!draft.value||!canReference.value||!props.active)return false;
  const base=draft.value;
  const activePage=navigation;
  checking.value=true;localError.value='';
  try{
    await Promise.all(items.map(item=>verifyReference(props.client,props.space,item)));
    for(const item of items){
      const reason=mismatch(item,props.catalog.find(row=>row.operationId===item.operationId));
      if(reason)throw new Error(reason);
    }
    if(base!==draft.value)throw new Error('草稿已变更，请重新选择');
    return props.active&&activePage===navigation&&props.access?.graphWrite===true;
  }catch(error){
    if(base===draft.value)localError.value=(error.code||error.message)+'。未修改草稿，请刷新目录核对原包。';
    return false;
  }finally{checking.value=false;}
}
async function addSample(items,point){
  if(graph.value.nodes.length||!await confirmPackages(items))return;
  const nodes=sampleNodes(items,props.space,point);
  const positions=Object.fromEntries(nodes.map(({nodeId},i)=>[nodeId,{x:36+i%2*260,y:42+Math.floor(i/2)*186}]));
  edit({graph:{...graph.value,nodes},editor:{...draft.value.editor,positions}});
  await nextTick();
  locate(nodes[0]);
}
async function add(item,point=null,configJson='{}',request=null){
  if(!await confirmPackages([item])||request&&offered.value!==request)return false;
  if(graph.value.nodes.length>=32){localError.value='当前规则已达到 32 个节点上限。';return false;}
  const node={nodeId:crypto.randomUUID(),packageDigest:item.packageDigest,operatorType:item.operatorType,
    catalogGeneration:item.catalogGeneration,configJson};
  const position=point??canvas.value.defaultPosition();
  if(!edit({graph:{...graph.value,nodes:[...graph.value.nodes,node]},
    editor:{...draft.value.editor,positions:{...draft.value.editor.positions,[node.nodeId]:position}}}))return false;
  selection(node);void nextTick(()=>locate(node));return true;
}
function drop(key,position){
  const item=packages.value.find(row=>packageKey(row)===key);
  if(item)void add(item,position);
}
function moveNode(id,position){
  edit({editor:{...draft.value.editor,positions:{...draft.value.editor.positions,[id]:position}}},false);
}
// 拖动期间只更新连线，不收起错误栏或改变工具条高度，避免目标端口在指针下方跳动。
const draggingPort=ref(false),rejectedPort=shallowRef(null);
watch([writable,graph,()=>props.active],()=>{
  rejectedPort.value=null;
  pendingPort.value=null;
  draggingPort.value=false;
});
const currentAnalysis=computed(()=>state.value.analysisCurrent?state.value.analysis:null);
const alarmLoaded=ref(false);
function toggleAlarm(event){
  if(event.currentTarget.open)alarmLoaded.value=true;
}
watch(()=>draft.value?.graphId,()=>{alarmLoaded.value=false;});
const alarmWritable=computed(()=>props.active&&writable.value&&!state.value.pending&&!state.value.saving
  &&!state.value.conflict&&!state.value.creating&&localError.value!=='GRAPH_TARGET_STALE'
  &&state.value.error!=='GRAPH_TARGET_STALE');
const chainIssues=computed(()=>graph.value
  ?changeChainIssues(graph.value,currentAnalysis.value,node=>!restriction(exactPackage(node))):[]);
const missingAlarmEdge=computed(()=>draft.value?.editor.scenarioPlan?.selection.kind==='ALARM'
  ?alarmRepair(graph.value,currentAnalysis.value):null);
function restoreAlarmEdge(issue){
  if(!issue||issue!==missingAlarmEdge.value||!alarmWritable.value||scenarioBusy.value||state.value.analyzing
    ||graph.value.nodes.some(n=>fromService(n)
      ?!resolvedNode(n,currentAnalysis.value)?.validationAttempt
      :restriction(exactPackage(n))))return;
  pendingPort.value=null;
  if(changeGraph({edges:issue.edges}))explicitPreview();
}

// 样本随编辑器快照保存，不改变正式节点参数。实际换线必须使用当前分析，走画布撤销和重新预览。
function applyStudy(base,study){
  if(!alarmWritable.value||base!==draft.value||!validStudy(study))return;
  edit({editor:{...base.editor,alarmStudy:study}},false);
}
function repairChain(base,issue){
  if(!alarmWritable.value||base!==draft.value||!chainIssues.value.includes(issue)||!issue.edges)return;
  pendingPort.value=null;
  changeGraph({edges:issue.edges});
  selection(issue.target);
  void nextTick(()=>locate(issue.target));
}
const affected=computed(()=>{
  if(!selectedNode.value)return [];
  const ids=downstream(graph.value,[selected.value]);
  return graph.value.nodes.filter(n=>n!==selectedNode.value&&ids.has(n.nodeId));
});
const reviewing=node=>!state.value.analysisCurrent&&state.value.review.has(node.nodeId);
const portName=(node,port)=>port.unavailable?port.portId:portLabel(node,port,resolvedNode(node,currentAnalysis.value));
const selectedConfig=computed(()=>selectedNode.value&&pageConfig(selectedNode.value));
const selectedProof=computed(()=>selectedNode.value&&resolvedNode(selectedNode.value,currentAnalysis.value));
const selectedTime=computed(()=>review.value.contexts.get(selected.value));
const editable=computed(()=>writable.value&&props.active&&!state.value.pending&&!state.value.saving&&
  !state.value.conflict&&!!selectedNode.value&&!!exactPackage(selectedNode.value)&&!!currentAnalysis.value);
// 专项面板只提交绑定本次草稿和解析回执的节点参数。切换节点、复核或撤权后迟到的应用均拒绝。
const panel=computed(()=>{
  const node=selectedNode.value,base=draftRevision(props.space,state.value),analysis=currentAnalysis.value;
  const snapshot=draft.value;
  function applyBatch(changes){
    if(!editable.value||snapshot!==draft.value||node!==selectedNode.value||analysis!==currentAnalysis.value||
       base.space!==props.space||!snapshot.editor.scenarioPlan){
      localError.value='STALE_NODE_CONFIG';return;
    }
    return scenarioChange(null,changes);
  }
  function apply(change){
    if(!editable.value||snapshot!==draft.value||node!==selectedNode.value||analysis!==currentAnalysis.value||
       base.space!==props.space||!selectedConfig.value){
      localError.value='STALE_NODE_CONFIG';return;
    }
    try{
      if(snapshot.editor.scenarioPlan)return applyBatch({[node.nodeId]:change});
      const next={...selectedConfig.value,...change};
      if(Object.hasOwn(change,'branchTime')&&timeError(selectedTime.value,next.branchTime))throw new Error();
      updateNode(node,{configJson:canonicalWireValue(next)});
      localError.value='';
    }catch{localError.value='无法应用当前参数，请核对时间能力、配置格式与大小。';}
  }
  return {node,base,graph:graph.value,analysis,scenario:analysis?state.value.scenario:null,
    scope:snapshot?.editor.scenarioPlan,applyBatch,proof:selectedProof.value,sources:sources.value,time:selectedTime.value,
    writable:editable.value,apply,locate};
});
function applyPoints(ids){
  try{panel.value.apply(pointConfig(selectedNode.value,selectedProof.value,ids));}
  catch{localError.value='测点或快照不可用，请核对后重新选择。';}
}
const candidates=computed(()=>{
  const from=pendingPort.value;
  if(!from||!currentAnalysis.value)return [];
  return graph.value.nodes.flatMap(node=>(analysisNode(node)?.ports??[])
    .filter(p=>p.direction==='INPUT').map(p=>{
      const to={nodeId:node.nodeId,portId:p.portId};
      return {node,port:p.portId,to,...portDecision(graph.value,currentAnalysis.value,from,to)};
    }));
});
const byInput=computed(()=>new Map(candidates.value.map(c=>[c.to.nodeId+'/'+c.port,c])));
function inputState(node,port){
  if(port.direction!=='INPUT')return '';
  const end={nodeId:node.nodeId,portId:port.portId};
  if(sameEnd(rejectedPort.value,end))return 'rejected';
  const choice=byInput.value.get(node.nodeId+'/'+port.portId);
  return choice?.match?'compatible':choice?.error?'incompatible':'';
}
function beginWire(event,node,port){
  draggingPort.value=true;
  choosePort(node,port,'OUTPUT');
  event.dataTransfer.setData('application/x-gewu-port',port);
}
function choosePort(node,port,direction){
  if(!writable.value)return;
  try{identity(port);}catch{localError.value='端口 ID 无效。';return;}
  if(!draggingPort.value||direction==='INPUT')localError.value='';
  if(direction==='OUTPUT'){
    if(!draggingPort.value)rejectedPort.value=null;
    pendingPort.value={nodeId:node.nodeId,portId:port};
    return;
  }
  const from=pendingPort.value;
  if(!from){localError.value='请先选择上游算子的输出端口。';return;}
  const to={nodeId:node.nodeId,portId:port};
  const source=graph.value.nodes.find(n=>n.nodeId===from.nodeId);
  const stale=!currentAnalysis.value&&[source,node].some(n=>{
    const prior=n&&analysisNode(n);
    return prior?.branchTime||prior?.pointOptions||prior?.ports.some(p=>p.guidance);
  });
  const {error}=stale?{error:'草稿已变化，请在预览更新后重新连接。'}
    :portDecision(graph.value,currentAnalysis.value,from,to);
  pendingPort.value=null;
  if(error){
    rejectedPort.value=to;
    localError.value=from.nodeId+' / '+from.portId+' → '+to.nodeId+' / '+port+' · '+error;
    canvas.value?.locate(node.nodeId,port);
    return;
  }
  changeGraph({edges:[...graph.value.edges,{edgeId:crypto.randomUUID(),from,to}]});
}
const recommended=computed(()=>{
  const from=pendingPort.value;
  if(draggingPort.value||!from||!currentAnalysis.value)return [];
  const source=graph.value.nodes.find(n=>n.nodeId===from.nodeId);
  const port=source&&analysisNode(source)?.ports.find(p=>p.portId===from.portId);
  return port?.guidance?candidates.value.filter(c=>c.match).slice(0,4)
    :recommendations(graph.value,currentAnalysis.value,from);
});
function updateNode(node,change){
  pendingPort.value=null;
  return changeGraph({nodes:graph.value.nodes.map(item=>item.nodeId===node.nodeId?{...item,...change}:item)});
}
const associationConfig=computed(()=>{
  if(selectedNode.value?.operatorType!=='gewu.member.association')return null;
  try{return configForPage(selectedNode.value.configJson);}catch{return null;}
});
function changeValidity(event){
  const seconds=event.target.valueAsNumber;
  if(!Number.isSafeInteger(seconds)||seconds<0||!Number.isSafeInteger(seconds*1000)){
    event.target.value=associationConfig.value.validForMillis/1000;
    return;
  }
  applyField(fieldChange(draftRevision(props.space,state.value),selectedNode.value,'validForMillis',seconds*1000));
}
function applyField(event){
  if(!writable.value||state.value.pending||state.value.saving||state.value.conflict)return;
  try{
    const {node,configJson}=validityPatch(props.space,state.value,event);
    updateNode(node,{configJson});
  }catch{localError.value='STALE_NODE_CONFIG';}
}
const inputConfig=computed(()=>{
  if(selectedNode.value?.operatorType!=='gewu.point.input')return null;
  try{return configForPage(selectedNode.value.configJson);}catch{return null;}
});
function bindPoint(point){
  if(!inputConfig.value||!writable.value)return;
  const next={...inputConfig.value};
  // 仅移除本地快照引用，保留来源及下游参数以便重选。资产目录和历史快照归控制服务所有。
  if(point)Object.assign(next,{timeField:'timestamp',timeUnit:'ms'},point.input);
  else delete next.snapshot;
  try{
    // 模板的输入与成员关联使用同一份新快照。只联动原配对，保留用户修改过的其他连线。
    const paired=point&&sourceTarget.value&&selected.value==='input'&&graph.value.edges.some(edge=>
      edge.from.nodeId==='input'&&edge.from.portId==='reading'&&edge.to.nodeId==='associate'&&edge.to.portId==='sample');
    if(!paired)return updateNode(selectedNode.value,{configJson:canonicalWireValue(next)});
    pendingPort.value=null;
    changeGraph({nodes:graph.value.nodes.map(node=>{
      if(node.nodeId==='input')return {...node,configJson:canonicalWireValue(next)};
      if(node.nodeId==='associate'&&node.operatorType==='gewu.member.association'){
        const config={...configForPage(node.configJson),...point.associate};
        return {...node,configJson:canonicalWireValue(config)};
      }
      return node;
    })});
  }
  catch{localError.value='测点配置超出限制，请核对原配置。';}
}
const needsOutput=computed(()=>{
  if(!sourceTarget.value||selectedNode.value?.operatorType!=='gewu.result.output')return false;
  try{return !configForPage(selectedNode.value.configJson).targets?.length;}catch{return false;}
});
function bindOutput(event){
  if(!writable.value||!needsOutput.value)return;
  const fields=new FormData(event.currentTarget);
  const config=configForPage(selectedNode.value.configJson);
  config.ruleVersion=String(fields.get('version')).trim();
  config.targets=[{id:String(fields.get('target')).trim(),bindingRevision:String(fields.get('revision'))}];
  updateNode(selectedNode.value,{configJson:canonicalWireValue(config)});
}
function titleChange(event){edit({title:event.target.value},false);}
function configChange(event){
  const node=selectedNode.value;
  if(!node)return;
  let configJson=event.target.value;
  if(draft.value.editor.scenarioPlan){
    try{configJson=scenarioWire(configForPage(configJson));}
    catch{event.target.value=node.configJson;localError.value='请使用可无损编辑的场景配置。';return;}
  }
  if(!updateNode(node,{configJson}))event.target.value=node.configJson;
}
async function replace(node){
  const picked=packages.value.find(item=>packageKey(item)===replacement.value);
  if(!picked||!await confirmPackages([picked])||node!==selectedNode.value||replacement.value!==packageKey(picked))return;
  config.value?.close();
  // 保留原配置和端口身份，让服务端指出变化。用户可逐条修复或删除连线。
  updateNode(node,{packageDigest:picked.packageDigest,catalogGeneration:picked.catalogGeneration,operatorType:picked.operatorType});
  replacement.value='';
}
function remove(node){
  config.value?.close();
  const positions={...draft.value.editor.positions};
  delete positions[node.nodeId];
  edit({graph:{...graph.value,nodes:graph.value.nodes.filter(item=>item.nodeId!==node.nodeId),
    edges:graph.value.edges.filter(e=>e.from.nodeId!==node.nodeId&&e.to.nodeId!==node.nodeId),
    terminals:(graph.value.terminals??[]).filter(t=>t.nodeId!==node.nodeId)},
    editor:{...draft.value.editor,positions}});
  selected.value='';if(pendingPort.value?.nodeId===node.nodeId)pendingPort.value=null;
}
function arrange(){
  // 只整理可视位置。未连接节点和临时环路保留，交由正式规划服务诊断。
  const remaining=new Set(graph.value.nodes.map(node=>node.nodeId)),order=[];
  while(remaining.size){
    const first=[...remaining].find(id=>!graph.value.edges.some(edge=>edge.to.nodeId===id&&remaining.has(edge.from.nodeId)))
      ??remaining.values().next().value;
    order.push(first);remaining.delete(first);
  }
  const positions=canvas.value.arrange(order);
  edit({editor:{...draft.value.editor,positions}},false);
  canvas.value?.reset();
}
function issueFor(edge){
  for(const [end,direction] of [[edge.from,'OUTPUT'],[edge.to,'INPUT']]){
    const node=graph.value.nodes.find(item=>item.nodeId===end.nodeId);
    if(!node)return '节点已移除';
    const ports=analysisNode(node)?.ports;
    if(state.value.analysisCurrent&&ports&&!ports.some(port=>port.portId===end.portId&&port.direction===direction))return '端口已变化';
  }
  return findings.value.some(row=>row.edgeId===edge.edgeId&&row.severity==='ERROR')
    ?'待修复':'';
}
// 新输出包在首次映射完成前还不能描述端口。只展示它声明的单输入，仍由正式规划验证。
function displayPorts(node){
  const row=analysisNode(node);
  // 已移除的测点只保留断线锚点，避免旧线看起来接到了同卡片上的另一测点。
  if(currentAnalysis.value&&node.operatorType==='asset.input'&&row?.pointOptions){
    const missing=new Set(graph.value.edges.filter(e=>e.from.nodeId===node.nodeId).map(e=>e.from.portId));
    for(const p of row.ports)if(p.direction==='OUTPUT')missing.delete(p.portId);
    return [...row.ports,...Array.from(missing,portId=>({direction:'OUTPUT',portId,unavailable:true}))];
  }
  return row?.ports??(node.operatorType===outputType&&exactPackage(node)
    ?[{direction:'INPUT',portId:'result'}]:null);
}
function applyOutputs(base,change,nodeId){
  const current=draftRevision(props.space,state.value);
  outputsOpen.value=false;
  if(!writable.value||!props.active||!current||Object.keys(base).some(k=>base[k]!==current[k])
      ||state.value.pending||state.value.saving||state.value.conflict||!state.value.analysisCurrent){
    localError.value='STALE_NODE_CONFIG';return;
  }
  selection(change.graph.nodes.find(n=>n.nodeId===nodeId));
  edit(change);
  hint.value='结果输出已更新，请核对预览后保存草稿。';
}
function openConfig(node){
  const item=exactPackage(node);
  if(!item)return;
  // 连续配置时合并中间预览。若停留在表单，仍要解析刚连好的上游字段。
  if(!state.value.analysisCurrent&&!state.value.analyzing)schedulePreview(1600);
  selection(node);localError.value='';
  if(node.operatorType===outputType){
    outputsOpen.value=true;
    if(writable.value&&!state.value.analyzing)explicitPreview();
    return;
  }
  void config.value.open({...node,...draftRevision(props.space,state.value)},item);
}
function applyConfig(binding,json,choices){
  const node=selectedNode.value;
  if(!writable.value||!node||props.space!==binding.space||binding.localRevision!==state.value.localRevision||
    draft.value.graphId!==binding.graphId||draft.value.revision!==binding.revision||node.nodeId!==binding.nodeId
    ||node.packageDigest!==binding.packageDigest||node.catalogGeneration!==binding.catalogGeneration||node.configJson!==binding.configJson){
    localError.value='STALE_NODE_CONFIG';return;
  }
  if(draft.value.editor.scenarioPlan){
    try{json=scenarioWire(configForPage(json));}
    catch{localError.value='请使用可无损编辑的场景配置。';return;}
  }
  if(!edit({graph:{...graph.value,nodes:graph.value.nodes.map(n=>n===node?{...n,configJson:json}:n)},
    editor:withReferences(draft.value,node,choices)}))return;
  hint.value=titleOf(node)+' 已更新，保存草稿后生效。';
}
function resetEditing(){
  outputsOpen.value=false;
  history.length=0;future.length=0;syncHistory();localError.value='';hint.value='';clearTimeout(previewTimer);
  referenceTicket++;referenceId.value='';reference.value=null;referenceError.value='';readingReference.value=false;
  switcher.value=false;selected.value='';pendingPort.value=null;zoom.value=1;
  config.value?.close();
}
// 重新载入同一规则也要清空撤销历史，不能把已放弃的编辑套回新基准。
watch(()=>state.value.draft,(current,previous)=>{
  if(current?.graphId!==previous?.graphId||(!state.value.dirty&&state.value.localRevision===0))resetEditing();
});
watch(()=>props.active,active=>{
  navigation++;
  listing.value=false;
  if(!active){clearTimeout(previewTimer);config.value?.close();outputsOpen.value=false;}
  else if(props.access)void listRules();
},{immediate:true});
// GET 没有本次主体的能力证明。保存回读完成或重新打开原件后，再按原修订预检。
watch(()=>[draft.value,props.active,state.value.pending,writable.value],()=>{
  if(draft.value?.editor.scenarioPlan&&canPlan.value&&!state.value.dirty&&!state.value.error
    &&!state.value.analyzing&&!state.value.analysisCurrent)schedulePreview(0);
});
watch(()=>draft.value?.revision,()=>{hint.value='';if(props.active&&props.access)void listRules();});
// 链接只提供定位意图。先按当前授权读取原规则，核实修订与节点后才能安装到画布。
let restoring=false;
watch(()=>props.target,async(target,previous,onCleanup)=>{
  let active=true;
  onCleanup(()=>{active=false;restoring=false;});
  if(target.view!=='graph'||!target.graph)return;
  const same=draft.value?.graphId===target.graph;
  if(same&&previous?.view==='graph'&&selected.value===(target.node??'')&&draft.value.revision===target.revision)return;
  restoring=true;
  // 首页的引用不能证明缓存仍是最新修订。重新鉴权并复用画布差异视图，保留本地编辑。
  if(same&&previous?.view==='home'&&!state.value.saving){
    await editor.compare(()=>active,()=>emit('denied',target.graph));
    if(!active||state.value.error||state.value.conflict){
      if(active)restoring=false;
      return;
    }
  }
  if(!same){
    await editor.load(target.graph,{target,current:()=>active});
    if(!active)return;
    await nextTick();
  }
  if(!active)return;
  if(draft.value?.graphId===target.graph){
    const node=graph.value.nodes.find(item=>item.nodeId===target.node);
    if((target.revision&&draft.value.revision!==target.revision)||(target.node&&!node)){
      localError.value='GRAPH_TARGET_STALE';
    }else if(node){
      selection(node);
      await nextTick();
      if(active){
        locate(node);
      }
    }else selected.value='';
    if(active&&!localError.value)rememberDraft();
  }
  if(active)restoring=false;
},{immediate:true,flush:'post'});
function rememberDraft(){
  emit('visit',{graph:draft.value.graphId,revision:draft.value.revision,node:selected.value});
}
watch([()=>draft.value?.graphId,()=>draft.value?.revision,selected],()=>{
  if(!props.active||restoring||!draft.value)return;
  rememberDraft();
  emit('locate',{graph:draft.value.graphId,revision:draft.value.revision,node:selected.value});
},{flush:'post'});
onBeforeUnmount(()=>clearTimeout(previewTimer));
onBeforeUnmount(()=>editor.discardPreview());
</script>

<template>
  <section class="graph-workbench" @keydown="shortcut">
    <div class="graph-header">
      <div><h1>{{draft?.title||'规则编排'}}</h1><p v-if="draft" class="muted mono">{{draft.graphId}}</p>
        <p v-else class="muted">从设备输入到结果输出，在画布上连接算子并验证数据流。</p>
      </div>
      <div v-if="draft" class="graph-header-tools">
        <button class="text-button" :aria-expanded="switcher" @click="switcher=!switcher">{{switcher?'收起':'切换 / 新建'}}</button>
        <span data-testid="graph-revision" class="graph-pill">修订 {{draft.revision}}</span>
        <span v-if="state.dirty" class="graph-pill warning">有未保存修改</span>
        <button v-if="state.dirty&&!state.saving" class="text-button" :disabled="state.pending" @click="editor.compare()">本地 {{state.localRevision}} · 对比修订</button>
        <button class="secondary" :disabled="!canUndo" @click="restore(true)">撤销</button>
        <button class="secondary" :disabled="!canRedo" @click="restore(false)">重做</button>
        <button class="secondary" :disabled="!writable||state.conflict||!!state.saving||state.analyzing||state.pending" @click="explicitPreview">{{state.analyzing?'分析中…':'预览计划'}}</button>
        <button class="primary" :disabled="!writable||state.conflict||!state.dirty||state.pending||Boolean(state.saving)
          ||(!!draft.editor.scenarioPlan&&(!currentAnalysis||currentAnalysis.status==='FAILED'||scenarioBusy))" @click="save">保存草稿</button>
        <PressureBatch v-if="access.graphWrite" :client="client" :space="space" :active="active" :draft="draft"
          :ready="batchReady" @binding="invalidateInput" @apply="applyBatch"/>
        <TemplateDraft v-if="access.graphWrite" :active="active" :draft="draft" :ready="canSwitch && !state.analyzing"
          :fingerprint="hasPlan?.planFingerprint"/>
        <button v-if="hasPlan" class="secondary" @click="debugSaved">调试规则</button>
        <button v-if="hasPlan&&!graph.nodes.some(n=>n.operatorType==='gewu.member.association')" class="primary"
          :disabled="!pointReady" @click="run">运行此修订</button>
      </div>
      <button v-else class="secondary" @click="emit('catalog')"><SignalIcon name="box"/>浏览算子</button>
      <button class="secondary" :disabled="state.pending||state.conflict||!!state.saving||!!recovery||
        state.error==='GRAPH_TARGET_STALE'||localError==='GRAPH_TARGET_STALE'"
        @click="energyOpen=true">电量核对</button>
    </div>
    <EnergyReview v-if="active&&energyOpen" :client="client" :space="space" :draft="draft"
      :node="selected" @close="energyOpen=false"/>
    <p v-if="draft?.editor.pressureScope?.members" class="notice">
      压差方案 · {{draft.editor.pressureScope.members.length}} 台 · {{draft.editor.pressureScope.plans?.length}} 份。
      范围与周期仅供草稿复核，运行仍按原图快照和参数执行。
    </p>
    <div v-if="sourceTarget" class="actions graph-origin">
      <span>来源模板</span>
      <button class="text-button" @click="emit('scenarios',sourceTarget)">{{sourceTarget.scenario}} · 修订 {{sourceTarget.templateRevision}}</button>
      <TemplateUpgrade v-if="access.graphWrite" :client="client" :space="space" :active="active" :state="state"
        :ready="batchReady" @apply="applyBatch"/>
      <button v-if="access.graphWrite" class="secondary" :disabled="!canSwitch"
        @click="emit('scenarios',{...sourceTarget,copyFrom:draft.graphId,copyRevision:draft.revision})">另存为独立规则</button>
      <small v-if="state.dirty">先保存当前修改再另存。</small>
    </div>
    <div v-if="recovery" class="notice graph-notice">
      此标签页有未保存的草稿，基准修订 {{recovery.draft.revision}}，本地修改 {{recovery.localRevision}}。
      <button class="secondary" :disabled="state.pending" @click="recover">恢复本地草稿</button>
      <button v-if="!recovery.save" class="text-button" :disabled="state.pending" @click="discardCopy">丢弃本地暂存</button>
    </div>
    <p v-if="storageError" role="alert">本地暂存不可用。请保留此页面并记下待查请求 ID。</p>
    <p v-if="!access?.graphWrite" class="notice">当前账户只有查看权限。请联系空间管理员开通规则编辑权限。</p>
    <div v-if="offered" class="notice">已从算子管理带入 {{offered.item.displayName||offered.item.packageId}} v{{offered.item.packageVersion}} · 目录代次 {{offered.item.catalogGeneration}}。{{draft?'确认后加入当前草稿。':'请先打开或新建规则。'}}
      <p class="mono small">{{offered.item.packageDigest}}</p>
      <button v-if="draft" class="primary" :disabled="!canReference" @click="applyOffer">加入当前规则</button>
      <button class="text-button" @click="offered=null">取消</button>
    </div>
    <div v-show="!draft||switcher" class="graph-open" :class="{'graph-start':!draft}">
      <form @submit.prevent="editor.create(newTitle)">
        <label>新规则名称<input v-model="newTitle" placeholder="例如 空压机温度监测" maxlength="256" required></label>
        <button :class="draft?'secondary':'primary'" :disabled="!writable||state.pending||Boolean(state.saving)||Boolean(state.creating)">创建规则</button>
      </form>
      <form @submit.prevent="editor.load(lookup)">
        <label v-if="draft&&directory.length">切换规则<select v-model="lookup"><option value="">从空间选择</option>
          <option v-for="row in directory" :key="row.graphId" :value="row.graphId">{{row.title}} · {{row.graphId.slice(0,8)}}</option>
        </select></label>
        <label>规则 ID<input v-model="lookup" placeholder="粘贴已有规则 ID" maxlength="128" required></label>
        <button class="secondary" :disabled="state.pending||Boolean(state.saving)||Boolean(state.creating)">打开规则</button>
      </form>
      <button v-if="state.dirty" class="text-button" :disabled="state.pending||Boolean(state.saving)"
        @click="editor.load(lookup.trim()||draft.graphId,{discard:true})">放弃修改并打开</button>
    </div>
    <div v-if="!draft" class="rule-directory">
      <h2>空间规则</h2>
      <ObjectList :scope="space" remember="graph" label="查找规则" :items="ruleChoices" :phase="listPhase" choice-class="rule-row"
        empty="输入规则名称并创建，或按 ID 打开已有规则。" :disabled="state.pending||!!state.creating"
        @select="editor.load($event.id)" @retry="listRules()">
        <template #tools><button class="secondary" :disabled="listing" @click="listRules()">刷新</button></template>
        <template #default="{item}">
          <SignalIcon name="graph"/><span><strong>{{item.label}}</strong><small class="mono">{{item.id}}</small></span>
          <span class="revision">修订 {{item.revision}}</span>
          <span class="graph-pill" :class="{warning:item.data.analysisState!=='VALID'}">{{statusLabels[item.data.analysisState]}}</span>
          <span class="actions">打开 <SignalIcon name="arrow"/></span>
        </template>
      </ObjectList>
      <button class="secondary" v-if="after" :disabled="listing" @click="listRules(true)">更多规则</button>
    </div>
    <div v-if="state.creating" class="notice graph-notice">
      <span>创建结果待确认</span> <code>{{ state.creating.requestId }}</code>
      <button class="text-button" :disabled="state.pending" @click="editor.recoverCreate('query')">查询原创建</button>
    </div>
    <div v-if="state.saving" class="notice graph-notice">
      <span>{{ state.saving.phase==='UNKNOWN'?'保存结果待确认':'保存处理中' }}</span> <code>{{ state.saving.input.saveId }}</code>
      <button class="text-button" :disabled="state.pending" @click="editor.recoverSave('query')">查询原保存</button>
      <template v-if="state.saving.phase!=='UNKNOWN'">
        <button class="text-button" :disabled="state.pending" @click="editor.recoverSave('resume')">接续原保存</button>
        <button class="text-button" :disabled="state.pending" @click="editor.recoverSave('cancel')">取消原保存</button>
      </template>
    </div>
    <p v-if="visibleError" class="error graph-notice" role="alert">{{errorLabels[visibleError]||visibleError}}
      <template v-if="state.error==='GRAPH_CONFIGURATION_NOT_ADMITTED'&&draft?.editor.scenarioPlan?.selection.kind==='POWER'">
        请重新预检 integral 的时间参数与 /targets。若目录已变化，可直接重选功率终点，保留当前编辑。
      </template>
      <template v-if="state.error==='GRAPH_CONFIGURATION_NOT_ADMITTED'&&draft?.graph.alarmDelivery">
        GRAPH_CONFIGURATION_NOT_ADMITTED · 请核对预检诊断、sustained-alarm.out 和 /alarmDelivery。若目录已变化，可重选告警目标，保留当前编辑。
      </template>
    </p>
    <div v-if="state.conflict&&!state.saving" class="notice graph-notice">
      服务端修订已变化，本地修改仍保留。请对比修订，或放弃本地修改后打开最新版本。
      <button class="text-button" :disabled="state.pending" @click="editor.load(draft.graphId,{discard:true})">放弃本地修改并读取最新修订</button>
    </div>
    <details v-if="state.comparison&&!state.saving" class="graph-notice" :open="state.conflict">
      <summary>服务端修订 {{state.comparison.revision}} 与本地修改 {{state.localRevision}}</summary>
      <RevisionDiff :before="state.comparison.revision" :after="'本地 '+state.localRevision"
        :changes="differences(state.comparison,draft)"/>
    </details>
    <div v-if="draft" class="flow-hint" role="status">
      <SignalIcon name="run"/>
      <span v-if="pendingPort&&!draggingPort">已选择输出 {{pendingPort.portId}}，点击另一个节点的输入完成连线。</span>
      <span v-else-if="state.analyzing">正在解析当前算子与端口…</span>
      <span v-else-if="approvalNeeded" class="approval-hint">部分参数未获运行许可。请在右侧复用已校验参数，或联系管理员核对。</span>
      <span v-else-if="review.issues.length" class="approval-hint">请先核对端口、字段和时间设置。</span>
      <span v-else-if="state.analysisCurrent&&state.analysis?.status==='VALID'">{{state.dirty?'校验通过，保存草稿后可调试和运行。':'规则已通过校验。调试与启动需相应空间权限。'}}</span>
      <span v-else>{{hint||'拖入算子并配置参数。拖动输出到输入，或依次点击两个端口。'}}</span>
      <button v-for="{node,port} in recommended" :key="node.nodeId+'/'+port" class="secondary"
        @click="choosePort(node,port,'INPUT');locate(node)">推荐连接 · {{titleOf(node)}} / {{port}}</button>
      <button v-if="pendingPort&&!draggingPort" class="text-button" @click="pendingPort=null">取消连线</button>
      <button v-if="firstIssue" class="text-button approval-hint" @click="locate(firstIssue.target)">
        定位首个问题 · {{titleOf(firstIssue.target)}} {{firstIssue.message}}</button>
      <a v-if="findings.length" href="#plan-diagnostics">查看 {{findings.length}} 条提示</a>
      <div class="canvas-tools">
        <button class="text-button" :disabled="!writable||!graph.nodes.length" @click="arrange">自动排列</button>
        <button class="text-button" aria-label="缩小画布" :disabled="zoom<=0.5" @click="zoom=(Math.round(zoom*10)-1)/10">−</button>
        <button class="text-button" aria-label="重置缩放" @click="zoom=1">{{Math.round(zoom*100)}}%</button>
        <button class="text-button" aria-label="放大画布" :disabled="zoom>=1.5" @click="zoom=(Math.round(zoom*10)+1)/10">＋</button>
      </div>
    </div>
    <ScenarioForm v-if="draft&&(!graph.nodes.length||draft.editor.scenarioPlan)" :key="draft.graphId"
      :directory="directory" :more="!!after" :listing="listing" @more="listRules(true)"
      :state="state" :api="api" :packages="packages" :writable="active&&writable" :busy="scenarioBusy||state.analyzing"
      @generate="scenarioChange" @retarget="scenarioChange($event,null,true)" @policy="windowPolicy" @patch="scenarioChange(null,$event)" @locate="locate"/>
    <ScenarioLifecycle v-if="active&&access.graphWrite&&['PRESSURE','REALTIME','WINDOW','ALARM','POWER'].includes(draft?.editor.scenarioPlan?.selection.kind)"
      :key="draft.graphId" :api="api" :state="state"
      :reference="sourceReference" @reference="sourceReference=$event"
      :enabled="canPlan&&!scenarioBusy&&!state.analyzing&&!review.issues.length"/>
    <CanvasTrial v-if="['WINDOW','ALARM','METER','POWER'].includes(draft?.editor.scenarioPlan?.selection.kind)" v-show="view==='trial'"
      :key="draft.graphId" :space="space" :state="state" :client="client" :active="active&&writable" @locate="locate"/>
    <ScenarioOutputs v-if="active&&view==='output'&&draft?.editor.scenarioPlan&&draft.editor.scenarioPlan.selection.kind!=='POWER'
        &&!managedAlarm(draft.graph,draft.editor.scenarioPlan)"
      :key="JSON.stringify([space,draft.graphId,draft.revision,draft.editor.scenarioPlan.editSequence])"
      :draft="draft" :api="api" :analysis="currentAnalysis" :scenario="state.scenario"
      :writable="canPlan&&!scenarioBusy&&!state.analyzing" @apply="applyTargets" @locate="locate"/>
    <RuleForm v-if="draft" ref="ruleForm" :space="space" :state="state" :selected="selected" :view="view"
      :writable="writable" :title-of="titleOf" :exact-package="exactPackage"
      @configure="openConfig" @locate="locate" @field-change="applyField"/>
    <details v-if="draft" :key="draft.graphId" @toggle="toggleAlarm">
      <summary>告警与事件统计 · 样本配置<span v-if="chainIssues.length"> · 检查 {{chainIssues.length}} 条分流连线</span></summary>
      <AlarmPanel v-if="alarmLoaded" :draft="draft" :writable="alarmWritable" :issues="chainIssues"
        @apply="applyStudy" @locate="locate" @repair="repairChain"/>
    </details>
    <div v-if="draft" class="graph-layout">
      <aside class="graph-palette">
        <div class="section-heading"><h2>可用算子</h2><button class="text-button" @click="emit('import')">导入</button></div>
        <TemperatureSample v-if="writable&&!graph.nodes.length" :catalog="packages" :client="client" :space="space"
          :key="draft.graphId"
          :busy="!canReference" @apply="addSample"/>
        <input type="search" aria-label="筛选可用算子" placeholder="搜索算子" v-model="search">
        <small class="muted">点击添加或拖至画布</small>
        <p v-if="!packages.length" class="muted">目录中暂无可用算子。</p>
        <button v-for="item in visiblePackages" :key="item.packageDigest" class="graph-package" type="button"
          :aria-label="'添加 '+(item.displayName||item.packageId)+' v'+item.packageVersion" :draggable="canReference" :disabled="!canReference"
          @dragstart="$event.dataTransfer?.setData('application/x-gewu-package',packageKey(item))" @click="add(item)">
          <SignalIcon name="node"/><strong :title="item.operatorType">{{item.displayName||item.packageId}}<br>
            v{{item.packageVersion}}{{item.selection==='RECOMMENDED'?' · 推荐':''}}
            <small v-if="packageUsage(item)" class="usage">图中 · {{packageUsage(item)}}</small>
          </strong><span>＋</span></button>
        <button v-if="moreAvailable" class="text-button" @click="emit('more')">加载更多算子</button>
        <button class="text-button" @click="emit('catalog')">查看算子说明</button>
      </aside>
      <GraphCanvas ref="canvas" :graph="graph" :positions="draft.editor.positions" :zoom="zoom"
        :selected="selected" :pending-port="pendingPort" :writable="writable" :title-of="titleOf"
        :has-issue="node=>nodeIssues(node).length" :issue-for="issueFor"
        @select="selection" @move="moveNode" @drop="drop" @cancel="pendingPort=null">
        <template #default="{node}">
            <button class="text-button" :disabled="!exactPackage(node)" @click="openConfig(node)">配置</button>
            <small v-if="reviewing(node)" class="approval-hint">待重检</small>
            <small v-if="!displayPorts(node)" class="port-help">{{state.analyzing?'解析端口中…':!exactPackage(node)?'原包不可用':state.analysisCurrent?'检查参数与诊断':'配置后预览端口'}}</small>
            <div v-else class="graph-ports">
              <button v-for="port in displayPorts(node)" :key="port.direction+'/'+port.portId" class="graph-port"
                :data-match="inputState(node,port)" :aria-invalid="inputState(node,port)==='rejected'"
                :aria-label="(port.direction==='INPUT'?'输入 ':'输出 ')+portName(node,port)" :title="port.portId"
                :class="{'graph-port-selected':pendingPort?.nodeId===node.nodeId&&pendingPort.portId===port.portId}"
                :disabled="!writable||port.unavailable" :data-direction="port.direction" :data-port-id="port.portId"
                :draggable="writable&&!port.unavailable&&port.direction==='OUTPUT'"
                @dragstart.stop="beginWire($event,node,port.portId)"
                @dragend="draggingPort=false;pendingPort=null" @dragover.prevent
                @drop.prevent.stop="port.direction==='INPUT'&&$event.dataTransfer.types.includes('application/x-gewu-port')&&choosePort(node,port.portId,'INPUT')"
                @click="choosePort(node,port.portId,port.direction)">
                {{ port.direction==='INPUT'?'输入':'输出' }} {{ portName(node,port) }}
                <small v-if="port.unavailable" class="approval-hint">已移除</small>
                <small v-else-if="currentAnalysis&&(port.guidance||unitOf(node,port))">{{[kindLabel(port),unitOf(node,port)].filter(Boolean).join(' · ')}}</small></button>
            </div>
        </template>
      </GraphCanvas>
      <aside class="graph-detail">
        <h2>规则详情</h2>
        <label>规则名称<input :disabled="!writable" :value="draft.title" maxlength="256" @input="titleChange"></label>
        <details v-if="writable&&availableRules.length" :open="approvalNeeded||undefined" class="reuse-settings">
          <summary>复用已有规则的参数</summary>
          <label>参考规则<select v-model="referenceId" @change="inspectReference">
            <option value="">选择已校验的规则</option>
            <option v-for="row in availableRules" :key="row.graphId" :value="row.graphId">{{row.title}} · {{row.graphId.slice(0,8)}}</option>
          </select></label>
          <p v-if="readingReference" role="status">正在对比…</p>
          <p v-if="referenceError" class="error">{{referenceError}}</p>
          <template v-if="reference">
            <p v-if="!suggested.length" class="small muted">没有可复用的差异。仅匹配相同算子包、代次且参数唯一的节点。</p>
            <template v-else>
              <p class="small">将使用参考修订 {{reference.revision}} 的参数替换下列节点，连线保持不变。可撤销。</p>
              <details v-for="change in suggested" :key="change.node.nodeId">
                <summary>{{titleOf(change.node)}}</summary><pre>{{change.configJson}}</pre>
              </details>
              <button class="secondary" @click="reuseParameters">应用 {{suggested.length}} 组参数</button>
            </template>
          </template>
        </details>
        <template v-if="selectedNode">
          <h3>{{ titleOf(selectedNode) }}</h3>
          <button class="text-button" @click="emit('references')">查看草稿引用清单</button>
          <p v-if="nodeIssues(selectedNode).length" class="notice small">{{diagnosticLabels[nodeIssues(selectedNode)[0].code]||'该节点需要调整，请查看下方诊断。'}}</p>
          <button class="primary" :disabled="!exactPackage(selectedNode)" @click="openConfig(selectedNode)"><SignalIcon name="tune"/>设置参数</button>
          <div v-if="affected.length" class="downstream">
            影响 {{affected.length}} 个下游
            <button v-for="next in affected" :key="next.nodeId" class="text-button"
              :aria-label="'定位下游 '+titleOf(next)"
              @click="locate(next)">{{titleOf(next)}}{{reviewing(next)?' · 待重检':nodeIssues(next).length?' · 需核对':''}}</button>
          </div>
          <template v-if="selectedConfig" :key="JSON.stringify([panel.base,selected,selectedProof?.validationAttempt])">
            <PointPorts v-if="selectedNode.operatorType==='asset.input'&&selectedProof?.pointOptions"
              :config="selectedConfig" :options="selectedProof.pointOptions" :writable="editable" @apply="applyPoints"/>
            <BranchTimeForm v-if="selectedTime" :context="selectedTime" :value="selectedConfig.branchTime"
              :writable="editable" :title-of="titleOf" :graph="graph" @locate="locate" @apply="panel.apply({branchTime:$event})"/>
            <p v-else-if="selectedConfig.branchTime" class="approval-hint">保留原分支时间，待当前修订确认能力。</p>
            <template v-if="!fromService(selectedNode)&&(!view||view==='business'||view==='canvas')">
              <slot name="window" v-bind="panel"/>
              <slot name="alarm" v-bind="panel" :repair="missingAlarmEdge" :restore-edge="restoreAlarmEdge"
                :ready="alarmWritable&&!scenarioBusy&&!state.analyzing"/>
              <slot name="energy" v-bind="panel">
                <EnergyNode v-if="active&&['METER','POWER'].includes(panel.scope?.selection.kind)"
                  :panel="panel" :client="client"/>
              </slot>
            </template>
            <slot v-if="view==='output'" name="outputs" v-bind="panel"/>
          </template>
          <label v-if="associationConfig">有效期（秒）
            <input type="number" min="0" step="1" :disabled="!writable||!!state.saving||state.pending"
              :value="associationConfig.validForMillis/1000" @change="changeValidity">
          </label>
          <form v-if="needsOutput&&writable" :key="selectedNode.nodeId" @submit.prevent="bindOutput">
            <p class="notice">请指定当前规则的输出目标。服务端会重新核对写入权限。</p>
            <label>输出规则版本<input name="version" required maxlength="128"></label>
            <label>输出目标 ID<input name="target" required maxlength="128"></label>
            <label>目标绑定修订<input name="revision" required pattern="0|[1-9][0-9]{0,127}"></label>
            <button class="secondary" :disabled="!!state.saving||state.pending">指定输出目标</button>
          </form>
          <template v-if="inputConfig">
            <p v-if="inputConfig.snapshot" class="small">{{inputConfig.snapshot.groupId}} · R{{inputConfig.snapshot.revision}} · {{inputConfig.fieldPath}}</p>
            <p v-else class="notice">当前草稿缺少测点绑定，请重新选点。</p>
            <PointPicker v-if="writable" :key="selectedNode.nodeId+selectedNode.configJson" :client="client" :space="space"
              :busy="!!state.saving||state.pending" @select="point=>point&&bindPoint(point)"/>
            <button v-if="writable&&inputConfig.snapshot" class="text-button danger"
              :disabled="!!state.saving||state.pending" @click="bindPoint(null)">移除草稿绑定</button>
          </template>
          <button v-if="selectedNode.operatorType==='gewu.point.input'" :disabled="!writable || !!state.saving || state.pending || !inputConfig?.snapshot"
            @click="repairInput(selectedNode)">核对成员与补绑</button>
          <p v-if="fromService(selectedNode)" class="notice">场景来源由工作台管理，预检和保存时重新核权。</p>
          <p v-else-if="!exactPackage(selectedNode)" class="notice">原算子不可用。请刷新目录，或在高级设置中重新绑定。</p>
          <div v-if="inherited.length" class="field-list" aria-label="字段继承">
            <h3>字段继承</h3>
            <div v-for="ref in inherited" :key="ref.parameter">
              <strong>{{ref.parameter}} ← {{ref.fieldId}}</strong>
              <small>{{ref.nodeId}} / {{ref.portId}} → {{ref.toPort}}</small>
              <small v-if="!currentAnalysis">保留原引用，待预览核对</small>
              <small v-else-if="!sourceKeys.has(ref.key)" class="approval-hint">继承失效，已保留原引用。请重连或重新选择字段。</small>
              <small v-else>引用有效</small>
            </div>
          </div>
          <details v-if="currentAnalysis&&analysisNode(selectedNode)?.ports.some(p=>p.guidance)">
            <summary>端口契约</summary>
            <PortSummary v-for="port in analysisNode(selectedNode).ports" :key="port.portId" :port="port"/>
          </details>
          <h3>输入字段</h3>
          <div v-if="sources.length" class="field-list">
            <div v-for="(field,i) in sources" :key="i"><strong>{{field.path}}</strong> {{field.unit}}
              <small>{{field.source}} / {{field.fromPort}} → {{field.toPort}} · {{field.type}} {{field.kind}} {{field.meaning}}</small></div>
          </div>
          <p v-else class="muted small">连接上游后预览计划，可查看字段类型与单位。来源节点无需上游。</p>
          <details v-if="outputs.length" :open="!sources.length||undefined">
            <summary>输出字段 · {{outputs.length}} 项</summary>
            <div class="field-list"><div v-for="(field,i) in outputs" :key="i"><strong>{{field.path}}</strong> {{field.unit}}
              <small>{{field.port}} · {{field.type}} {{field.kind}} {{field.meaning}}</small></div></div>
          </details>
          <details><summary>高级设置</summary>
          <fieldset :disabled="!writable||fromService(selectedNode)">
          <label>配置 JSON<textarea :value="selectedNode.configJson" maxlength="65536" spellcheck="false"
            @change="configChange"></textarea></label>
          <p v-if="!fromService(selectedNode)&&!exactPackage(selectedNode)" class="muted">原包绑定当前不可选。刷新目录后可更新绑定。</p>
          <label>更新包绑定<select v-model="replacement"><option value="">选择可用算子</option>
            <option v-for="item in packages" :key="item.packageDigest" :value="packageKey(item)">{{ item.displayName||item.packageId }} v{{item.packageVersion}} · {{ item.catalogGeneration }}</option></select></label>
          <button class="text-button" :disabled="!replacement||!canReference" @click="replace(selectedNode)">应用包绑定</button>

          <label>手动端口 ID<input v-model="manualPort" maxlength="128"></label>
          <button class="text-button" :disabled="!manualPort" @click="choosePort(selectedNode,manualPort,'OUTPUT')">选择为输出</button>
          <button class="text-button" :disabled="!manualPort||!pendingPort" @click="choosePort(selectedNode,manualPort,'INPUT')">连接至输入</button>
          </fieldset></details>
          <button class="text-button danger" :disabled="!writable||fromService(selectedNode)" @click="remove(selectedNode)">移除节点及其连线</button>
        </template>
        <p v-else class="muted">选择节点可配置参数、查看输入字段。</p>
        <p v-if="pendingPort" class="muted">已选输出 {{ pendingPort.portId }}，请选择输入端口。
          </p>
      </aside>
    </div>
    <div v-if="draft" class="graph-results">
      <section><h2>连线</h2><p v-if="!graph.edges.length" class="muted">暂无连线。</p>
        <div v-for="(edge,index) in graph.edges" :key="edge.edgeId+'-'+index" data-testid="graph-edge" class="graph-result-row">
          <span>{{ graph.nodes.find(node=>node.nodeId===edge.from.nodeId)?titleOf(graph.nodes.find(node=>node.nodeId===edge.from.nodeId)):'已移除节点' }}
            · {{edge.from.portId}} → {{graph.nodes.find(n=>n.nodeId===edge.to.nodeId)?titleOf(graph.nodes.find(n=>n.nodeId===edge.to.nodeId)):'已移除节点'}} · {{edge.to.portId}}</span>
          <button v-if="issueFor(edge)" class="graph-pill warning"
            @click="canvas.locate(edge.to.nodeId,edge.to.portId)">{{ issueFor(edge) }} · 定位输入</button>
          <button :disabled="!writable" class="text-button" :title="'断开至 '+edge.to.nodeId+' / '+edge.to.portId"
            @click="changeGraph({edges:graph.edges.filter((_,i)=>i!==index)})">删除连线</button>
        </div>
      </section>
      <SavedContractReport v-if="draft" :client="client" :space="space" :graph="draft.graphId" :revision="draft.revision"
        @debug-saved="emit('debug-saved',$event)"/>
      <section v-if="state.analysis" id="plan-diagnostics"><h2>执行计划与诊断</h2>
        <p v-if="!state.analysisCurrent" class="muted">上次分析对应较早的草稿，请重新预览。</p>
        <p v-else class="graph-pill" :class="{warning:review.issues.length}" data-testid="graph-analysis-status">{{ review.issues.length?'需修复':statusLabels[state.analysis.status] }}</p>
        <slot v-if="view==='trial'&&(!draft.editor.scenarioPlan||hasPlan)" name="trial"
          :graph="graph" :scope="draft.editor.scenarioPlan" :scenario="state.scenario" :base="draftRevision(space,state)" :analysis="currentAnalysis" :saved="Boolean(hasPlan)"
          :selected="selected" :locate="locate"/>
        <PointPreflight v-if="needsPointCheck" :draft="draft" :active="active" :api="api"
          :fingerprint="hasPlan?.planFingerprint" @decision="pointDecision=$event" @locate="canvas.locate($event)"/>
        <PointLifecycle :result-rule="resultRule" :analysis="state.analysis"
            v-if="!draft.editor.scenarioPlan&&(resultRule||graph.nodes.some(n=>n.operatorType==='gewu.member.association'))"
            :key="draft.graphId" ref="lifecycle" :api="api" :draft="draft" :active="active"
            :fingerprint="hasPlan?.planFingerprint" :dirty="state.dirty" :point-ready="pointReady"/>
        <template v-if="state.analysisCurrent&&state.analysis.plan">
          <SamplingTrial v-if="active&&hasPlan?.sampling?.nodes?.length&&graph.nodes.some(n=>n.operatorType==='asset.input')"
            :key="JSON.stringify([space,draft.graphId,draft.revision,hasPlan.planFingerprint])"
            :api="api" :draft="draft" :fingerprint="hasPlan.planFingerprint"/>
          <PointPreview v-if="graph.nodes.some(n=>n.operatorType==='gewu.member.association')"
            ref="pointPreview" :active="active"
            :api="api" :draft="draft" :analysis="state.analysis" :saved="Boolean(hasPlan)"
            :catalog="catalog" @locate="locate" @run="lifecycle?.open()" @trial="recordTrial"/>
          <p>{{ state.analysis.plan.stages.length }} 个执行阶段 · {{ state.analysis.plan.exchanges.length }} 条阶段交换</p>
          <div v-for="stage in state.analysis.plan.stages" :key="stage.stageId" class="graph-result-row">
            <strong>{{ {SOURCE:'来源',OPERATOR:'计算',SINK:'输出'}[stage.role]||stage.role }}</strong>
            <span>{{ stage.nodeIds.map(id=>graph.nodes.find(node=>node.nodeId===id)).filter(Boolean).map(titleOf).join(' → ') }}</span>
          </div>
          <div v-for="exchange in state.analysis.plan.exchanges" :key="exchange.exchangeId" class="graph-result-row">
            <span>{{ exchange.fromPort }} → {{ exchange.toPort }}</span><code>{{ exchange.mode }}</code>
          </div>
        </template>
        <DiagnosticList :rows="diagnostics" @locate="locate"/>
      </section>
    </div>

    <div class="graph-receipts">
      <form @submit.prevent="editor.lookupSave(requestId)"><label>保存请求 ID<input v-model="requestId" maxlength="128" required></label>
        <button class="secondary" :disabled="Boolean(state.saving)||state.pending">查询历史保存</button></form>
      <p v-if="state.receipt" class="muted" data-testid="graph-receipt">{{ state.receipt.phase==='COMMITTED'?'已保存修订 '+state.receipt.resultRevision:state.receipt.phase }}
        · <code>{{ state.receipt.saveId }}</code></p>
    </div>
    <CanvasOutputs v-if="active&&outputsOpen&&selectedNode?.operatorType===outputType&&exactPackage(selectedNode)"
      :state="state" :api="api" :selected="selected" :available="exactPackage"
      :writable="writable&&!state.pending&&!state.saving&&!state.conflict"
      @close="outputsOpen=false" @apply="applyOutputs" @preview="explicitPreview"/>
    <GraphNodeConfig :references="inherited" :sources="sources" ref="config" :api="client" :space="space" :plugin-origin="pluginOrigin" @apply="applyConfig"/>
  </section>
</template>
