<script setup>
import {computed,nextTick,ref,shallowRef,onBeforeUnmount,provide,readonly,toRef,watch} from 'vue';
import {workspaceKey,subscribe} from './shell/workspace.js';
import EntryPage from './shell/EntryPage.vue';
import {useWindowVisit} from './shell/window-visit.js';
import WindowEvidence from './shell/WindowEvidence.vue';
import ObjectRevision from './shared/ObjectRevision.vue';
import RuleViews from './shared/RuleViews.vue';
import {useVisits} from './home/visits.js';
import AssetPanel from './assets/AssetPanel.vue';
import AcquisitionPanel from './components/AcquisitionPanel.vue';
import {PreviewLifecycle} from './preview/preview-lifecycle.js';
import OperatorForm from './components/OperatorForm.vue';
import SignalIcon from './components/SignalIcon.vue';
import OperatorImport from './components/OperatorImport.vue';
import CatalogManager from './components/CatalogManager.vue';
import PackageDeclaration from './components/PackageDeclaration.vue';
import CatalogReferences from './components/CatalogReferences.vue';
import {checkDescriptor,mismatch,restriction,sameBinding,selectionLabels,stateLabels} from './catalog/package-reference.js';
import GraphWorkspace from './components/GraphWorkspace.vue';
import ScenarioWindow from './graph/window/ScenarioWindow.vue';
import AlarmSettings from './graph/alarm/AlarmSettings.vue';
import ScenarioTemplates from './components/ScenarioTemplates.vue';
import TimeRunWorkspace from './components/TimeRunWorkspace.vue';
import {useObservation} from './run/observation.js';
import RunSummary from './run/RunSummary.vue';
import RunMonitor from './run/RunMonitor.vue';
import './run/observations.css';
import DebugWorkspace from './components/DebugWorkspace.vue';

import ObjectList from './shared/ObjectList.vue';
import {readFailure} from './shared/interaction.js';

const props=defineProps({session:{type:Object,required:true},route:{type:Object,required:true},page:{type:Object,required:true}});
const emit=defineEmits(['navigate','locate']);
const {space,access,client:api,pluginOrigin,generation,signal}=props.session;
const section=computed(()=>props.route.view);
const monitor=useObservation(props.session,section);
function openSection(view,target=undefined){
  if(!signal.aborted)emit('navigate',view,target);
}
function locate(view,target){
  if(!signal.aborted&&section.value===view)emit('locate',target);
}
provide(workspaceKey,{
  space,access,generation,signal,client:api,route:readonly(toRef(props,'route')),navigate:openSection,
  page:toRef(props,'page'),
  subscribe:(start,receive)=>subscribe(signal,start,receive)
});
const busy=ref(false),catalog=ref([]),nextAfter=ref(null),error=ref('');
const view=shallowRef({phase:'EMPTY',session:null,item:null,descriptor:null,draft:{},error:null,closures:[]});
const pane=ref(null),bridgeState=ref(''),diagnostic=ref(''),staged=ref(false);let selection=0;
const managementItem=ref(null),managementCurrent=ref(true),catalogRefreshing=ref(false);
let catalogRead=0,managementSelection=0;
const tab=ref('info'),graphView=ref(null);
const evidence=useWindowVisit(props,openSection);
const {impact,snapshot,error:evidenceError,active:showEvidence,loading:checkingImpact}=evidence;
// 五个视图只持有画布暴露的身份。编辑、保存和未决请求仍由原编辑器管理。
const ruleTab=ref('');
const binding=computed(()=>{
  const editor=graphView.value;
  if(!editor?.currentGraph)return null;
  return Object.freeze({spaceId:space,graphId:editor.currentGraph,graphRevision:editor.currentRevision,
    nodeId:props.route.node,template:editor.sourceTarget,readOnly:!access.graphWrite});
});
watch(()=>binding.value?.graphId,()=>ruleTab.value='');
const visits=useVisits({client:api,space,access,signal});
// 每次进入时恢复独立的筛选副本。只记展示条件，禁止复制权限、运行观测或草稿内容。
watch(()=>props.page,page=>{
  const saved=page.filters.get('summary');
  if(!saved)return;
  if(page.view==='run')Object.assign(monitor,saved);
  if(page.view==='home'){
    visits.search.value=saved.search;
    visits.favorites.value=saved.favorites;
  }
});
watch([()=>props.page,()=>monitor.query,()=>monitor.filter,()=>monitor.threshold,visits.search,visits.favorites],
  ([page,query,filter,threshold,search,favorites])=>{
    if(page.view==='run')page.filters.set('summary',{query,filter,threshold});
    if(page.view==='home')page.filters.set('summary',{search,favorites});
  },{immediate:true,flush:'post'});
const graphGeneration=ref(0);
function forgetGraph(graph){
  visits.forget(graph);
  // 服务拒绝原对象后卸载画布。恢复暂存仍须通过服务复核。
  if(graphView.value?.currentGraph===graph){
    graphGeneration.value++;
    repair.value=null;
    preparedGraph.value=null;
    debugGraph.value=null;
  }
}
// 草稿基准只在当前工作台会话内传递。地址和浏览器历史均不能重建一次可写的往返。
const repair=shallowRef(null);
function repairInput(context){
  repair.value=context;
  openSection('assets',{group:context.snapshot.groupId});
}
function returnToInput(change){
  const context=repair.value;
  repair.value=null;
  if(!context||signal.aborted)return;
  const target=graphView.value.finishRepair(context,change);
  openSection('graph',target);
}
watch(()=>props.route,next=>{
  if(next.view!=='assets'||next.group!==repair.value?.snapshot.groupId||next.source)repair.value=null;
});
const catalogPhase=ref('READY');
const catalogChoices=computed(()=>catalog.value.map(item=>({
  id:item.operationId,revision:item.catalogGeneration,label:item.displayName||item.packageId,
  detail:[item.operatorType,item.packageId,item.packageVersion,item.packageDigest].join(' '),disabled:!!restriction(item),data:item
})));
const catalogSelection=computed(()=>{
  const item=tab.value==='manage'?managementItem.value:tab.value==='info'&&view.value.session&&view.value.item;
  return item?{id:item.operationId,revision:item.catalogGeneration}:null;
});
const catalogMain=ref(null),catalogSearch=ref(null),transferring=ref(false);
const readingDescriptor=ref(false);
const previewBlocked=computed(()=>{
  const {item}=view.value;
  if(!item)return '';
  if(catalogRefreshing.value)return '正在核对目录';
  return mismatch(item,catalog.value.find(row=>row.operationId===item.operationId));
});
const mayOffer=computed(()=>access?.graphWrite===true&&view.value.phase==='READY'
  &&!view.value.session?.readOnly&&bridgeState.value==='ACTIVE'&&!previewBlocked.value&&!transferring.value&&!readingDescriptor.value);
async function useOperator(){
  const item=view.value.item;
  if(!item||!mayOffer.value)return;
  const session=view.value.session;
  const token=selection;
  transferring.value=true;
  try{
    const snapshot=await pane.value.readConfig();
    if(token!==selection||session.sessionId!==view.value.session?.sessionId||view.value.session.readOnly)return;
    if(previewBlocked.value||view.value.phase!=='READY'||BigInt(view.value.session.deadlineMillis)<=BigInt(Date.now()))
      throw new Error('包或预览已失效，请刷新目录后再选择。');
    openSection('graph');
    graphView.value.offer(item,JSON.stringify(snapshot.config));
  }catch(e){if(session.sessionId===view.value.session?.sessionId)diagnostic.value=message(e);}
  finally{transferring.value=false;}
}
const preparedGraph=shallowRef(null);
const debugGraph=shallowRef(null);
const phaseNames={EMPTY:'请选择一个算子',OPENING:'正在准备配置页面',READY:'配置预览',UNKNOWN:'结果待确认',CLOSING:'关闭处理中',CLOSED:'预览已关闭',FAILED:'暂时无法打开'};
const bridgeNames={WAIT_READY:'正在加载页面',WAIT_ACK:'正在初始化页面',ACTIVE:'页面已就绪',ERROR:'页面未就绪',DISPOSED:'页面已关闭'};
function message(cause){return cause?.code??cause?.message??'REQUEST_NOT_COMPLETED';}
const lifecycle=new PreviewLifecycle({api,spaceId:space,
  onChange:state=>{view.value=state;},onInvalidate:()=>{pane.value?.dispose();bridgeState.value='';}});
const refreshTimer=setInterval(()=>lifecycle.refresh(),3000);
// 目录和预览只属于当前空间的页面实例。离开目录关闭预览，离开空间连同所有业务页一起卸载。
watch(section,(next,previous)=>{
  if(previous==='catalog')void close();
  // 目录与画布共享包列表。离开两者后，未完成的分页和刷新都不能向再次进入的页面提交。
  if(!['catalog','graph'].includes(next)){
    ++catalogRead;
    busy.value=false;
    catalogRefreshing.value=false;
    return;
  }
  if((!catalog.value.length||catalogPhase.value==='LOADING')&&!catalogRefreshing.value)void refreshCatalog();
},{immediate:true});
async function more(){
  if(busy.value||catalogRefreshing.value||!nextAfter.value)return;
  const read=catalogRead,pageAfter=nextAfter.value;
  busy.value=true;
  try{
    const page=await api.catalog(space,pageAfter);
    if(read!==catalogRead)return;
    catalog.value.push(...page.items.map(item=>({...item,pageAfter})));
    nextAfter.value=page.nextAfter;
  }catch(cause){if(read===catalogRead)error.value=message(cause);}
  finally{if(read===catalogRead)busy.value=false;}
}
function focusDetails(){
  void nextTick(()=>{
    catalogMain.value?.focus({preventScroll:true});
    catalogMain.value?.scrollIntoView({block:'start'});
  });
}
function manage(item){
  tab.value='manage';void close();managementSelection++;
  managementItem.value=item;managementCurrent.value=true;focusDetails();
  locate('catalog',{installation:item.operationId});
}
// 直达和后退只按安装 ID 恢复管理区。目录尚未覆盖后续页时，不用同名包代替目标。
watch([()=>props.route,()=>catalog.value.length,catalogPhase],([target])=>{
  if(target.view!=='catalog')return;
  if(!target.installation){
    if(tab.value==='manage')tab.value='info';
    return;
  }
  if(tab.value==='manage'&&managementItem.value?.operationId===target.installation)return;
  tab.value='info';
  if(catalogPhase.value!=='READY')return;
  const item=catalog.value.find(row=>row.operationId===target.installation);
  if(item)manage(item);
},{immediate:true});
function showReferences(){
  if(section.value==='catalog')locate('catalog',{});
  else openSection('catalog',{});
  tab.value='references';void close();focusDetails();
}
function locateReference(nodeId){
  // 以引用清单的精确节点生成本次地址，避免画布恢复上次选中项时覆盖新定位。
  const target=graphView.value?.referenceTarget(nodeId);
  if(target)openSection('graph',target);
}
function backToList(){
  const input=catalogSearch.value.$el.querySelector('input[type=search]');
  input.focus();
  input.scrollIntoView({block:'center'});
}
async function refreshCatalog(){
  const read=++catalogRead,selection=managementSelection,item=tab.value==='manage'?managementItem.value:null;
  busy.value=false;
  error.value='';
  catalogRefreshing.value=true;
  catalogPhase.value='LOADING';
  if(item)managementCurrent.value=false;
  // 列表游标只控制目录展示。已选包独立查询原安装记录，移除后仍可核对其墓碑和历史。
  const list=api.catalog(space).then(page=>{
    if(read!==catalogRead)return;
    catalog.value=page.items;nextAfter.value=page.nextAfter;catalogPhase.value='READY';
  }).catch(cause=>{
    if(read!==catalogRead)return;
    catalogPhase.value=readFailure(cause);
    catalog.value=[];nextAfter.value=null;
    if(catalogPhase.value==='DENIED'){
      ++managementSelection;
      managementItem.value=null;
      tab.value='info';void close();
    }
  }).finally(()=>{if(read===catalogRead)catalogRefreshing.value=false;});
  const selected=item&&api.catalogSelection(space,item).then(async current=>{
    if(read!==catalogRead||selection!==managementSelection)return;
    // 安装记录可以证明移除，不能把旧策略携带到新的目录代次。
    await list;
    if(read!==catalogRead||selection!==managementSelection)return;
    const row=catalog.value.find(entry=>entry.operationId===item.operationId);
    if(row&&row.packageDigest===current.packageDigest&&row.catalogGeneration===current.catalogGeneration&&row.state===current.state)
      managementItem.value=row;
    else if(item.selection!=null&&current.state==='AVAILABLE'){
      error.value='请重新加载原包所在目录页并核对授权。';return;
    }else managementItem.value={...current,selection:null};
    managementCurrent.value=true;
  }).catch(cause=>{if(read===catalogRead&&selection===managementSelection)error.value=message(cause);});
  await Promise.all([list,selected,lifecycle.refresh()]);
}
async function select(item){
  if(restriction(item)||catalogRefreshing.value)return;
  locate('catalog',{});
  tab.value='info';focusDetails();
  const token=++selection;error.value='';diagnostic.value='';staged.value=false;readingDescriptor.value=true;
  try{
    const descriptor=checkDescriptor(item,await api.descriptor(space,item.packageDigest));
    if(token!==selection)return;
    const reason=mismatch(item,catalog.value.find(row=>row.operationId===item.operationId));
    if(reason)throw new Error(reason);
    await lifecycle.open(item,descriptor);
  }
  catch(cause){
    if(token!==selection)return;
    error.value=message(cause);
    // 新清单读取失败时撤下上次预览，避免用户把旧配置误当作刚选中的包。
    await lifecycle.close();
  }finally{if(token===selection)readingDescriptor.value=false;}
}
async function tryExample(example){
  const {item,descriptor,session,phase}=view.value;
  if(phase!=='READY'||session?.readOnly||previewBlocked.value)return;
  ++selection;diagnostic.value='';staged.value=true;
  await lifecycle.open(item,descriptor,{initialDraft:example});
}
function stage(config){try{lifecycle.stage(config);staged.value=true;}catch(cause){diagnostic.value=message(cause);}}
async function readConfig(){try{await pane.value?.readConfig();}catch(cause){diagnostic.value=message(cause);}}
async function reload(){diagnostic.value='';await lifecycle.reload();}
async function close(){++selection;readingDescriptor.value=false;await lifecycle.close();}
function showImport(){
  if(section.value==='catalog')locate('catalog',{});
  else openSection('catalog',{});
  tab.value='import';void close();focusDetails();
}
function openSavedRun(graph){
  preparedGraph.value=graph;
  openSection('run',{});
}
function openSavedDebug(report){
  debugGraph.value={...report};
  openSection('debug',{graph:report.graphId,revision:report.revision});
}
function validateConfiguration(snapshot,options){
  const session=view.value.session;
  if(view.value.phase!=='READY'||!session||BigInt(session.deadlineMillis)<=BigInt(Date.now()))throw new Error('SESSION_NOT_ACTIVE');
  return api.validateConfiguration(session,snapshot,options);
}
onBeforeUnmount(()=>{++selection;++catalogRead;clearInterval(refreshTimer);pane.value?.dispose();void lifecycle.close();});
</script>
<template>
  <EntryPage v-if="section==='home'" :visits="visits" :editor="graphView"
    :has-runs="!!monitor.data?.items.length" @denied="forgetGraph">
    <template #tools>
      <button v-if="!impact&&!evidenceError" class="text-button" :disabled="checkingImpact"
        @click="evidence.load(true)">{{checkingImpact?'核对中…':'查询窗口异常'}}</button>
    </template>
    <template #impact>
      <section v-if="impact" class="window-impact">
        <ObjectRevision :context="impact.context" title="窗口异常">
          <button class="primary" @click="evidence.open">定位窗口节点 <SignalIcon name="arrow"/></button>
        </ObjectRevision>
        <p>{{impact.impact}}</p>
      </section>
      <p v-else-if="evidenceError" role="alert" class="notice">{{evidenceError}}
        <button class="text-button" @click="evidence.load(true)">重新读取</button>
      </p>
    </template>
    <RunSummary :monitor="monitor" compact/>
  </EntryPage>
  <template v-if="showEvidence">
    <WindowEvidence v-if="snapshot" :snapshot="snapshot" :diagnosing="section==='diagnostic'"
      @diagnose="evidence.go('diagnostic')" @deny="evidence.deny"/>
    <div v-else-if="evidenceError" class="notice" role="alert">{{evidenceError}}
      <button class="text-button" @click="openSection('home')">返回首页</button>
    </div>
    <p v-else class="notice" role="status">正在核实原修订与事件权限…</p>
  </template>
  <main v-if="section==='assets'&&!route.source">
    <AssetPanel :context="repair" @return="returnToInput" @locate="locate('assets',$event)"
      @binding-changed="graphView.invalidateInput($event)"/>
  </main>
  <AcquisitionPanel :session="session" :route="route" @navigate="openSection" @locate="locate('ingress',$event)"/>
  <p v-if="section==='graph'&&['FAILED','DENIED'].includes(catalogPhase)" role="alert" class="error">当前算子目录不可用。 <button class="text-button" @click="refreshCatalog">重试读取算子</button></p>
  <main v-show="section==='catalog'" class="workspace">
    <aside class="catalog-panel">
      <div class="section-heading"><h2>算子目录</h2><span v-if="catalogPhase==='READY'" class="count">{{catalog.length}}{{nextAfter?'+':''}}</span></div>
      <button class="primary import-action" @click="showImport"><SignalIcon name="upload"/>导入算子包</button>
      <button v-if="graphView?.references.length" class="secondary" @click="showReferences">草稿引用清单 · {{graphView.references.length}}</button>
      <ObjectList ref="catalogSearch" :scope="space" remember="catalog" label="搜索算子" placeholder="名称、类型、版本或摘要" empty="本空间暂无算子，请先导入。"
        :items="catalogChoices" :phase="catalogPhase" :selected="catalogSelection" choice-class="operator-card"
        @select="select($event.data)" @retry="refreshCatalog">
        <template #default="{item}">
          <SignalIcon name="node"/><span><strong>{{item.label}}</strong>
            <small :class="{recommended:item.data.selection==='RECOMMENDED'}">v{{item.data.packageVersion}} · {{restriction(item.data)||selectionLabels[item.data.selection]||stateLabels[item.data.state]}}</small>
            <small class="mono">{{item.id}} · 代次 {{item.revision}}</small></span>
        </template>
        <template #actions="{item}">
          <button class="text-button" :disabled="catalogRefreshing" @click="manage(item.data)">管理</button>
        </template>
      </ObjectList>
      <div class="actions"><button class="text-button" @click="refreshCatalog">刷新目录</button>
        <button v-if="nextAfter" class="secondary" :disabled="busy||catalogRefreshing" @click="more">加载更多</button></div>
    </aside>
    <div class="catalog-main" ref="catalogMain" tabindex="-1">
      <button class="text-button catalog-return" @click="backToList">返回目录列表</button>
      <p v-if="route.installation && tab!=='manage' && catalogPhase==='READY'" class="notice" role="status">
        {{nextAfter?'当前页未找到原安装记录，请加载更多。':'原安装记录不可见，请核对空间与安装 ID。'}}
      </p>
      <p v-if="error" role="alert" class="error">{{error}}</p>
      <CatalogReferences v-if="tab==='references'" :rows="graphView.references" :title="graphView.ruleTitle" @locate="locateReference"/>
      <OperatorImport v-show="tab==='import'" :client="api" :access="access" :space="space" @changed="refreshCatalog"/>
      <CatalogManager v-if="api" v-show="tab==='manage'" :api="api" :space="space" :item="managementItem" :catalog-current="managementCurrent" :access="access" @changed="refreshCatalog"/>
      <section v-show="tab==='info'" class="preview-panel">
        <div v-if="!view.session&&['EMPTY','CLOSED','CLOSING'].includes(view.phase)" class="preview-empty">
          <SignalIcon name="box"/><h2>查看算子与参数</h2>
          <p>选择目录中的算子，查看参数说明、默认值和配置页面。</p>
          <p>点“管理”可查询验证记录，或在授权范围内禁用、重验和移除算子。</p>
          <button class="secondary" @click="openSection('graph')">打开画布 <SignalIcon name="arrow"/></button>
        </div>
        <template v-else>
          <div class="section-heading"><h2>{{view.item?.displayName||view.item?.packageId||'配置预览'}}</h2>
            <span v-if="view.session?.readOnly" class="read-only">只读</span>
            <button v-if="access?.graphWrite" class="primary" :disabled="!mayOffer" @click="useOperator">带入规则编排</button>
          </div>
          <p v-if="previewBlocked" class="notice">{{previewBlocked}}，不能带入规则。请重新核对原包。</p>
          <PackageDeclaration v-if="view.descriptor" :item="view.item" :descriptor="view.descriptor"
            :references="graphView.references.filter(row=>sameBinding(row,view.item))"
            :editable="view.phase==='READY'&&!view.session?.readOnly&&!previewBlocked&&!readingDescriptor" @example="tryExample"/>
          <div class="preview-toolbar"><span class="status-dot" :class="{ready:bridgeState==='ACTIVE'}"></span>
            <span>{{bridgeNames[bridgeState]||phaseNames[view.phase]}}</span>
            <div class="toolbar-actions">
              <button class="text-button" :disabled="bridgeState!=='ACTIVE'" @click="readConfig">读取页面配置</button>
              <button class="text-button" :disabled="!view.item||view.phase==='OPENING'" @click="reload">重新加载页面</button>
              <button class="text-button" @click="close">关闭预览</button>
            </div>
          </div>
          <p v-if="view.error||diagnostic" class="error" role="alert">{{view.error||diagnostic}}</p>
          <div v-if="view.phase==='UNKNOWN'" class="notice">操作结果尚未确认。<button class="text-button" @click="lifecycle.resolveUnknown()">查询原操作</button><button class="text-button" @click="lifecycle.resolveUnknown({prepare:true})">接续准备</button></div>
          <OperatorForm v-if="view.phase==='READY'&&view.session" :key="view.session.sessionId" ref="pane" :api="api"
            :session="view.session" :descriptor="view.descriptor" :baseline="view.draft" :plugin-origin="pluginOrigin" :validate="validateConfiguration"
            @change="stage" @status="bridgeState=$event" @diagnostic="diagnostic=$event" @reload="reload"/>
          <div class="notice"><strong>{{staged?'配置已暂存于本页':'配置预览仅供本页使用'}}</strong>
            <p>加入规则并保存草稿后，配置才会随规则保留。</p>
            <details :open="staged||undefined"><summary>暂存内容</summary><pre data-testid="draft-json">{{JSON.stringify(view.draft,null,2)}}</pre></details>
          </div>
        </template>
        <div v-if="view.closures.length" class="closures"><strong>资源关闭进度</strong><div v-for="row in view.closures" :key="row.requestId"><span class="small mono">{{row.sessionId||row.requestId}}</span><span>{{row.phase==='CLOSED'?'服务已确认释放':row.phase==='CLOSING'?'关闭已请求，等待服务确认':'关闭结果待确认'}}</span></div></div>
      </section>
    </div>
  </main>
  <ScenarioTemplates :editor="graphView" @locate="locate('scenarios',$event)"/>
  <RuleViews v-if="section==='graph'&&binding" v-model="ruleTab" :binding="binding">
    <template #trial><p class="muted">同窗均温、持续告警与计数、表计班次与自然日、功率分钟积分可在下方核验隔离计划。试算报告不授予正式运行资格。</p></template>
    <template #output><p class="muted">场景图请在下方核对发布目标。已有输出算子请在画布选择节点配置。</p></template>
    <template #business>
      <div class="business-nodes">
        <strong>业务配置</strong>
        <span v-if="!graphView.references.length" class="muted">还没有可配置的节点，请先在画布添加算子。</span>
        <button v-for="node in graphView.references" :key="node.nodeId" class="text-button"
          :aria-label="'配置定位 '+node.nodeId" @click="graphView.locateNode(node.nodeId)">
          {{node.displayName||node.operatorType}} · {{node.nodeId}}
        </button>
      </div>
    </template>
  </RuleViews>
  <GraphWorkspace ref="graphView" :key="graphGeneration" @visit="visits.visit" @denied="forgetGraph"
    :view="ruleTab"
    @scenarios="openSection('scenarios',$event)"
    :target="route" @locate="locate('graph',$event)" :access="access" :more-available="!!nextAfter" @more="more" @references="showReferences" @catalog="openSection('catalog')" @import="showImport" v-show="section==='graph'" :active="section==='graph'" :client="api" :space="space"
    :catalog="catalog" :plugin-origin="pluginOrigin" @run-saved="openSavedRun" @debug-saved="openSavedDebug" @repair="repairInput">
    <template #window="panel">
      <ScenarioWindow v-if="panel.scope?.selection.kind==='WINDOW'&&['window','equal'].includes(panel.node.nodeId)"
        :panel="panel"/>
    </template>
    <template #alarm="panel">
      <AlarmSettings v-if="panel.scope?.selection.kind==='ALARM'"
        :key="JSON.stringify([panel.base,panel.node.nodeId,panel.proof?.validationAttempt])" v-bind="panel"/>
    </template>
  </GraphWorkspace>
  <DebugWorkspace v-show="section==='debug'" :active="section==='debug'" :client="api" :space="space"
    :binding="debugGraph" :editor="graphView" @run-saved="openSavedRun"/>
  <TimeRunWorkspace :target="route" @locate="locate('run',$event)" v-show="section==='run'" :active="section==='run'" :client="api" :space="space"
    :prepared-graph="preparedGraph">
    <RunMonitor :monitor="monitor" @locate="locate('run',$event)"/>
  </TimeRunWorkspace>
</template>
