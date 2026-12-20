<script setup>
import {computed,ref,shallowRef,onBeforeUnmount,provide,readonly,toRef,watch} from 'vue';
import {workspaceKey,subscribe} from './shell/workspace.js';
import EntryPage from './shell/EntryPage.vue';
import AcquisitionPanel from './components/AcquisitionPanel.vue';
import {PreviewLifecycle} from './preview/preview-lifecycle.js';
import OperatorForm from './components/OperatorForm.vue';
import SignalIcon from './components/SignalIcon.vue';
import OperatorImport from './components/OperatorImport.vue';
import CatalogManager from './components/CatalogManager.vue';
import GraphWorkspace from './components/GraphWorkspace.vue';
import TimeRunWorkspace from './components/TimeRunWorkspace.vue';
import DebugWorkspace from './components/DebugWorkspace.vue';

import ObjectList from './shared/ObjectList.vue';
import {readFailure} from './shared/interaction.js';

const catalogStateLabels={AVAILABLE:'可用',DISABLED:'已禁用',UPLOADED:'等待重验',VALIDATING:'验证中',REJECTED:'验证未通过',REMOVING:'移除中',REMOVED:'已移除'};
const props=defineProps({session:{type:Object,required:true},route:{type:Object,required:true}});
const emit=defineEmits(['navigate','locate']);
const {space,access,client:api,pluginOrigin,generation,signal}=props.session;
const section=computed(()=>props.route.view);
function openSection(view,target=undefined){
  if(!signal.aborted)emit('navigate',view,target);
}
function locate(view,target){
  if(!signal.aborted&&section.value===view)emit('locate',target);
}
provide(workspaceKey,{
  space,access,generation,signal,client:api,route:readonly(toRef(props,'route')),navigate:openSection,
  subscribe:(start,receive)=>subscribe(signal,start,receive)
});
const busy=ref(false),catalog=ref([]),nextAfter=ref(null),error=ref('');
const view=shallowRef({phase:'EMPTY',session:null,item:null,descriptor:null,draft:{},error:null,closures:[]});
const pane=ref(null),bridgeState=ref(''),diagnostic=ref(''),staged=ref(false);let selection=0;
const managementItem=ref(null),managementCurrent=ref(true),catalogRefreshing=ref(false);
let catalogRead=0,managementSelection=0;
const tab=ref('info'),graphView=ref(null);
const catalogPhase=ref('READY');
const catalogChoices=computed(()=>catalog.value.map(item=>({
  id:item.operationId,revision:item.catalogGeneration,label:item.displayName||item.packageId,
  detail:[item.operatorType,item.packageId].join(' '),disabled:item.state!=='AVAILABLE',data:item
})));
const catalogSelection=computed(()=>{
  const item=tab.value==='manage'?managementItem.value:tab.value==='info'&&view.value.session&&view.value.item;
  return item?{id:item.operationId,revision:item.catalogGeneration}:null;
});
async function useOperator(){
  const item=view.value.item;
  if(!item||view.value.phase!=='READY'||view.value.session?.readOnly)return;
  const session=view.value.session;
  try{
    const snapshot=await pane.value.readConfig();
    if(session.sessionId!==view.value.session?.sessionId||view.value.session.readOnly)return;
    openSection('graph');
    graphView.value.offer(item,JSON.stringify(snapshot.config));
  }catch(e){if(session.sessionId===view.value.session?.sessionId)diagnostic.value=message(e);}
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
  if(['catalog','graph'].includes(next)&&!catalog.value.length&&!catalogRefreshing.value)void refreshCatalog();
},{immediate:true});
async function more(){if(busy.value||catalogRefreshing.value||!nextAfter.value)return;const read=catalogRead;busy.value=true;try{const page=await api.catalog(space,nextAfter.value);if(read!==catalogRead)return;catalog.value.push(...page.items);nextAfter.value=page.nextAfter;}catch(cause){if(read===catalogRead)error.value=message(cause);}finally{busy.value=false;}}
function manage(item){tab.value="manage";void close();managementSelection++;managementItem.value=item;managementCurrent.value=true;}
async function refreshCatalog(){
  const read=++catalogRead,selection=managementSelection,item=managementItem.value;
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
    if(catalogPhase.value==='DENIED'){
      ++managementSelection;
      catalog.value=[];nextAfter.value=null;managementItem.value=null;
      tab.value='info';void close();
    }
  }).finally(()=>{if(read===catalogRead)catalogRefreshing.value=false;});
  const selected=item&&api.catalogSelection(space,item).then(current=>{
    if(read!==catalogRead||selection!==managementSelection)return;
    if(current.state!==item.state||current.catalogGeneration!==item.catalogGeneration)managementItem.value=current;
    managementCurrent.value=true;
  }).catch(cause=>{if(read===catalogRead&&selection===managementSelection)error.value=message(cause);});
  await Promise.all([list,selected,lifecycle.refresh()]);
}
async function select(item){
  tab.value='info';
  const token=++selection;error.value='';diagnostic.value='';staged.value=false;
  try{const descriptor=await api.descriptor(space,item.packageDigest);if(token!==selection)return;await lifecycle.open(item,descriptor);}
  catch(cause){if(token===selection)error.value=message(cause);}
}
function stage(config){try{lifecycle.stage(config);staged.value=true;}catch(cause){diagnostic.value=message(cause);}}
async function readConfig(){try{await pane.value?.readConfig();}catch(cause){diagnostic.value=message(cause);}}
async function reload(){diagnostic.value='';await lifecycle.reload();}
async function close(){++selection;await lifecycle.close();}
function showImport(){tab.value='import';void close();openSection('catalog');}
function openSavedRun(graph){
  preparedGraph.value=graph;
  openSection('run');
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
  <EntryPage v-if="['home','assets'].includes(section)" :view="section" @navigate="openSection"/>
  <AcquisitionPanel v-if="section==='ingress'" :client="api" :space="space"/>
  <p v-if="section==='graph'&&['FAILED','DENIED'].includes(catalogPhase)" role="alert" class="error">当前算子目录不可用。 <button class="text-button" @click="refreshCatalog">重试读取算子</button></p>
  <main v-show="section==='catalog'" class="workspace">
    <aside class="catalog-panel">
      <div class="section-heading"><h2>算子目录</h2><span class="count">{{catalog.length}}{{nextAfter?'+':''}}</span></div>
      <button class="primary import-action" @click="showImport"><SignalIcon name="upload"/>导入算子包</button>
      <ObjectList :scope="space" label="搜索算子" placeholder="搜索名称、类型或 ID" empty="本空间暂无算子，请先导入。"
        :items="catalogChoices" :phase="catalogPhase" :selected="catalogSelection" choice-class="operator-card"
        @select="select($event.data)" @retry="refreshCatalog">
        <template #default="{item}">
          <SignalIcon name="node"/><span><strong>{{item.label}}</strong>
            <small>v{{item.data.packageVersion}} · {{catalogStateLabels[item.data.state]||item.data.state}}</small>
            <small class="mono">{{item.id}} · 代次 {{item.revision}}</small></span>
        </template>
        <template #actions="{item}">
          <button class="text-button" @click="manage(item.data)">管理</button>
        </template>
      </ObjectList>
      <div class="actions"><button class="text-button" @click="refreshCatalog">刷新目录</button>
        <button v-if="nextAfter" class="secondary" :disabled="busy||catalogRefreshing" @click="more">加载更多</button></div>
    </aside>
    <div class="catalog-main">
      <p v-if="error" role="alert" class="error">{{error}}</p>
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
            <button v-if="access?.graphWrite" class="primary" :disabled="bridgeState!=='ACTIVE'||view.session?.readOnly" @click="useOperator">带入规则编排</button>
          </div>
          <p class="muted small mono">{{view.item?.operatorType}} · {{view.item?.packageVersion}}</p>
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
  <GraphWorkspace ref="graphView" :target="route" @locate="locate('graph',$event)" :access="access" :more-available="!!nextAfter" @more="more" @catalog="openSection('catalog')" @import="showImport" v-show="section==='graph'" :active="section==='graph'" :client="api" :space="space"
    :catalog="catalog" :plugin-origin="pluginOrigin" @run-saved="openSavedRun" @debug-saved="openSavedDebug"/>
  <DebugWorkspace v-show="section==='debug'" :active="section==='debug'" :client="api" :space="space"
    :binding="debugGraph" @run-saved="openSavedRun"/>
  <TimeRunWorkspace :target="route" @locate="locate('run',$event)" v-show="section==='run'" :active="section==='run'" :client="api" :space="space"
    :prepared-graph="preparedGraph"/>
</template>
