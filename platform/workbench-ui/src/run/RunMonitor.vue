<script setup>
import {computed,ref,shallowRef,watch} from 'vue';
import {matchRun,runTarget,targetNotice} from '../home/run-target.js';
import {runVisits} from '../home/run-visits.js';
import GraphCanvas from '../graph/GraphCanvas.vue';
import {useWorkspace} from '../shell/workspace.js';
import {attention,deliveryLabel,label} from './diagnostics.js';
import {memberFacts,runAssessment} from '../home/run-summary.js';
import {memberCoverage} from './node-samples.js';
import NodeEvidence from './NodeEvidence.vue';
import RunSummary from './RunSummary.vue';
import RunControls from './RunControls.vue';
import ManagedTransfer from './ManagedTransfer.vue';
import RunEvidence from './RunEvidence.vue';
import StageProgress from './StageProgress.vue';
import {stageCurve} from './backlog.js';

const props=defineProps({monitor:{type:Object,required:true}});
const emit=defineEmits(['locate']);
const m=props.monitor;
const {route,navigate}=useWorkspace();
const detail=computed(()=>route.value.view==='run' && !!route.value.group);
const current=computed(()=>detail.value && m.data?.items.find(row=>
  matchRun(row,route.value)) || null);
const notice=computed(()=>targetNotice(current.value,route.value));
// 同一运行可继续推进，原事件的地址不能直接展示后续事件的画布或控制入口。
const replaced=computed(()=>current.value && route.value.event && route.value.event!==current.value.eventId);
const sample=shallowRef(null),canvas=ref(null);
const row=computed(()=>m.phase==='FROZEN' && sample.value ? sample.value : current.value);
// 冻结的采样有自己的节点和证据，浏览历史节点不能改写实时运行的返回地址。
const historyNode=ref(null);
const selected=computed(()=>sample.value ? historyNode.value : route.value.node || row.value?.nodeId);
const selectedNode=computed(()=>row.value?.nodes.find(n=>n.nodeId===selected.value));
const expanded=ref(false);
const members=computed(()=>row.value.members.filter(m=>expanded.value||row.value.members.length<=6||
  !['VALID','RECOVERED'].includes(m.state)));
watch([()=>route.value.operation,()=>route.value.group,sample],()=>expanded.value=false);
const visits=runVisits(m);
const visit=computed(()=>{
  if (!current.value || m.phase!=='LIVE' || notice.value) return null;
  const target=runTarget(current.value);
  return {...target,node:selected.value,observedAt:route.value.observedAt??target.observedAt};
});
// 只记录已核对的运行与选中节点。冻结历史不覆盖实时定位，撤权后清除本次空间的引用。
watch([visit,()=>m.phase],([target,phase])=>{
  if (phase==='DENIED') visits.clear();
  else if (target) visits.remember(target);
},{immediate:true});
const behindTarget=computed(()=>current.value && route.value.observedAt &&
  Date.parse(current.value.observedAt)<Date.parse(route.value.observedAt));
// 受管图不能套用旧点规则许可。即使投影损坏或未提供决定，也不挂载旧命令组件。
const managed=computed(()=>current.value&&Object.hasOwn(current.value,'managedTransfer'));
const handover=ref(null),handoverLink=ref(null);
const showHandover=computed(()=>managed.value&&!notice.value&&!sample.value);
const assessment=computed(()=>row.value && runAssessment(row.value,
  m.phase==='FROZEN'||(m.phase==='LIVE'&&!behindTarget.value)));
const causeNode=computed(()=>assessment.value?.node);
const curve=computed(()=>current.value && !notice.value && m.phase==='LIVE'
  ?stageCurve(m.api.space,current.value):null);
function locateStage(node) {
  if (node===selected.value) canvas.value?.locate(node);
  // 保留原运行的历史项，浏览器后退可回到原节点和观察时刻。
  else navigate('run',{...runTarget(current.value),...route.value,node});
}
const positions=computed(()=>Object.fromEntries(row.value.nodes.map(({nodeId},i)=>
  [nodeId,{x:24+(i%6)*226,y:30+Math.floor(i/6)*150}])));
function select(node) {
  if (sample.value) {
    historyNode.value=node.nodeId;
    return;
  }
  if (node.nodeId!==selected.value) emit('locate',{...route.value,node:node.nodeId});
}
function freeze(point) {
  if (replaced.value || (m.phase!=='FROZEN' && assessment.value.expired)) return;
  m.freeze();
  sample.value=point;
  historyNode.value=point?.nodeId;
}
function resume() {
  sample.value=null;
  m.resume();
}
watch([()=>route.value.view,()=>route.value.operation,()=>route.value.group,
  ()=>route.value.graph,()=>route.value.scope,()=>route.value.version,()=>route.value.event],()=>{
  sample.value=null;
  if (m.phase==='FROZEN') resume();
});
watch(()=>m.phase,phase=>{ if (phase!=='FROZEN') sample.value=null; });
watch([canvas,selected],()=>canvas.value?.locate(selected.value),{flush:'post'});
</script>
<template>
  <RunSummary v-if="route.view==='run'&&!detail" :monitor="monitor"/>
  <section v-if="detail" class="observations" aria-label="运行诊断">
    <div class="obs-line">
      <button class="text-button" @click="navigate('run',{})">返回运行总览</button>
      <h2>{{current?.title}} · {{route.group}} / {{route.operation}}</h2>
      <button v-if="m.phase==='FROZEN'" class="primary" @click="resume">返回实时</button>
      <template v-else>
        <template v-if="visit">
          <button :aria-pressed="visits.pinned(visit)"
            :disabled="!visits.pinned(visit)&&visits.pins.length>=visits.limit"
            @click="visits.toggle(visit)">{{visits.pinned(visit)?'取消运行收藏':'收藏运行位置'}}</button>
          <small v-if="!visits.pinned(visit)&&visits.pins.length>=visits.limit">收藏已满，请先在首页移除一项。</small>
        </template>
        <button v-if="current&&!replaced&&!assessment.expired" @click="freeze(null)">暂停观察</button>
        <button :disabled="m.loading" @click="m.refresh">刷新观测</button>
      </template>
    </div>
    <p v-if="m.phase==='DENIED'" class="error" role="alert">没有运行观测权限。</p>
    <p v-else-if="m.phase==='FROZEN'" class="obs-warning" role="status">观察已冻结，未暂停规则。下方仅显示所选快照。</p>
    <p v-else-if="m.phase!=='LIVE'" class="obs-warning" role="status">
      {{m.phase==='LOADING'?'正在重新读取':'观测不可用或停更'}}，当前状态未知。{{current&&!replaced?'以下是最后快照。':''}}
    </p>
    <p v-else-if="notice" role="alert" class="obs-warning">{{notice}}</p>
    <template v-if="replaced">
      <p v-if="assessment.interrupted" class="obs-warning">{{assessment.title}} · {{assessment.reason}}</p>
      <button v-if="m.phase==='LIVE'&&!assessment.expired" class="text-button"
        @click="navigate('run',runTarget(current))">查看该运行最新观测</button>
    </template>
    <template v-else-if="row && current">
      <p class="muted">{{m.phase==='LIVE'&&!assessment.expired?'实时':'快照'}} {{row.observedAt}} · 运行范围 {{current.runScope}}
        <template v-if="!managed"> · 持有代次 {{current.ownerEpoch}}</template>
      </p>
      <div class="obs-line obs-version">
        <strong>正式运行版 {{current.version}}</strong>
        <span>最新发布版 {{current.latestVersion??'未知'}}</span>
        <small>规则 {{current.graphId}}</small>
        <button v-if="showHandover" class="secondary" ref="handoverLink" @click="handover.focus()">核对版本交接</button>
        <div v-if="current.latestVersion && current.version!==current.latestVersion" class="obs-impact">
          <strong>当前运行沿用冻结版本</strong>
          <span v-for="(change,index) in current.changes" :key="index">{{change}}</span>
          <span v-if="!current.changes.length">差异未提供</span>
        </div>
      </div>
      <div v-if="assessment.expired" class="obs-states">当前状态未知，以下仅供核对快照。</div>
      <div v-else class="obs-line obs-states">
        <span>{{assessment.interrupted?'父实例':'实例'}} <b>{{label(row.instance)}}</b></span>
        <span>{{assessment.interrupted?'受管':'计算'}} <b>{{label(row.calculation)}}</b></span>
        <span>提交 <b>{{label(row.commit)}}</b></span><span>交付 <b>{{deliveryLabel(row.delivery)}}</b></span>
      </div>
      <div v-if="!assessment.expired" class="obs-line">
        <strong :class="{'obs-fail':causeNode&&row.cause==='FAILED','obs-wait':causeNode&&row.cause!=='FAILED'}">{{assessment.title}}</strong>
        <span>{{assessment.kind==='none'?row.reason:assessment.reason}}</span>
        <span v-if="causeNode&&row.waitMillis!=null">{{attention(row,m.threshold)?'优先关注 · ':''}}等待 {{row.waitMillis}} ms</span>
        <button v-if="causeNode" class="text-button" @click="canvas.locate(causeNode.nodeId)">定位{{causeNode.operatorType}}</button>
      </div>
      <small v-if="causeNode" class="mono">节点 {{causeNode.nodeId}}</small>
      <small v-if="row.eventId" class="mono">事件 {{row.eventId}}</small>
      <p v-if="curve?.invalid" class="obs-warning">分段数据无法核对，请刷新观测。</p>
      <StageProgress v-else-if="curve" :key="curve.key" :curve="curve" :selected="selected" @locate="locateStage"/>
      <small v-else-if="assessment.interrupted">中断前的分段读数不能代表当前进度。</small>
      <small v-else-if="!assessment.expired">
        {{row.cause==='MISSING'?'缺少依据。':row.nodes.some(n=>n.state==='WAITING_PERIOD')?'业务等待，尚未到周期。':''}}
        当前摘要未提供分段曲线，可返回总览按运行 ID 单独查询阶段进度。
      </small>
      <div class="obs-line obs-timeline">
        <h3>{{current.history.length?'成员时间线':'成员最近值'}}</h3>
        <button v-for="point in current.history" :key="point.observedAt" :aria-pressed="row===point"
          :disabled="m.phase!=='FROZEN'&&assessment.expired"
          @click="freeze(point)">{{point.elapsedMillis/1000}} 秒</button>
        <small v-if="current.history.length">按采样时间查看，仅冻结观察</small>
      </div>
      <div v-if="row.members.length" class="obs-line obs-coverage">
        <strong v-if="row.expectedMembers!=null">有效成员 {{memberCoverage(row).valid}} / {{row.expectedMembers}}</strong>
        <span>{{memberFacts(row.members)}}</span>
        <span v-if="row.expectedMembers>row.members.length" class="obs-wait">成员明细不全</span>
        <button v-if="row.members.length>6" class="text-button" :aria-expanded="expanded"
          @click="expanded=!expanded">{{expanded?'收起成员':'查看全部 '+row.members.length+' 条读数'}}</button>
      </div>
      <div class="obs-members">
          <p v-if="!row.members.length">本次观测未提供成员读数。</p>
        <div v-for="member in members" :key="member.assetId">
          <strong :class="{'obs-wait':['EXPIRED','MISSING','INVALIDATED'].includes(member.state)}">{{member.assetId}} · {{label(member.state)}}</strong>
          <span v-if="member.state==='EXPIRED'">采样自然过期</span>
          <span v-if="member.state==='INVALIDATED'">{{member.invalidReason??'原因未知'}}
            <template v-if="member.cause"> · 来自 {{member.cause.assetId}} / {{member.cause.businessPointId}}</template>
          </span>
          <span>最后有效 {{member.lastValidAt??'未知'}}</span>
        </div>
      </div>
      <GraphCanvas v-if="row.nodes.length" ref="canvas" :graph="row" :positions="positions" :selected="selected"
        :has-issue="n=>n.nodeId===causeNode?.nodeId" @select="select">
        <template #default="{node}"><small :title="node.nodeId">{{node.nodeId}}</small><strong>{{deliveryLabel(node.state)}}</strong></template>
      </GraphCanvas>
      <NodeEvidence v-if="!managed&&!assessment.expired&&selectedNode" :node="selectedNode" :row="row" :monitor="m"
        @locate="id=>canvas.locate(id)"/>
      <p v-else-if="!assessment.expired&&!selected&&row.nodes.length" class="muted">选择节点查看端口与运行证据。</p>
      <p v-if="selected&&!row.nodes.some(n=>n.nodeId===selected)" class="obs-warning">此快照没有指定节点。</p>
      <RunEvidence v-if="!managed&&!assessment.expired" :row="row" :monitor="m"/>
    </template>
  </section>
  <ManagedTransfer v-if="showHandover" :key="JSON.stringify([row.graphId,row.operationId,row.runScope,row.groupId])"
    ref="handover" :row="current" :monitor="m" @back="handoverLink.focus()"/>
  <RunControls v-else-if="!managed" :row="replaced||current?.eventExpired||behindTarget?null:current" :monitor="m"/>
</template>
