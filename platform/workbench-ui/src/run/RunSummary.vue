<script>
// 仅首页摘要直达时传递一次范围，普通“查询运行状态”仍恢复上次总览的筛选。
const pendingRange=new WeakMap();
</script>
<script setup>
import {computed,nextTick,onMounted,ref,watch} from 'vue';
import {causes,deliveryLabel,frameKey,keyOf,label} from './diagnostics.js';
import {matchRun,targetNotice,runTarget} from '../home/run-target.js';
import {emptyFilters,filterRuns,focusCounts,focusRanges,memberFacts,summarizeRuns} from '../home/run-summary.js';
import {resolveVisit,runVisits,visitKey} from '../home/run-visits.js';
import {useWorkspace} from '../shell/workspace.js';
import CommitArchive from './CommitArchive.vue';
import StageExplorer from './StageExplorer.vue';
import ManagedRunQuery from './ManagedRunQuery.vue';
import SamplingPublication from './SamplingPublication.vue';
import {commitArchive,formatCount,stageCurve} from './backlog.js';

const props=defineProps({monitor:{type:Object,required:true},compact:Boolean});
const {navigate,page}=useWorkspace();
const m=props.monitor;
const modes={all:'全部运行',issue:'已核实异常',unknown:'状态未知'};
const mode=ref('all'),expanded=ref(false),origin=ref(null);
const filters=ref(emptyFilters()),pins=ref(false),visitOrigin=ref('');
const visits=runVisits(m);
const list=ref(null),links=ref(null);
const showingStages=ref(false);
const instances=['RUNNING','INTERRUPTED','PAUSED','STOPPED','FAILED'];
const targets=computed(()=>[...new Set([filters.value.target,
  ...(m.data?.items??[]).flatMap(row=>row.deliveries.map(d=>d.targetId))].filter(Boolean))].sort());

function reset(range='all') {
  filters.value={...emptyFilters(),range};
  m.query=m.filter='';
  origin.value=null;
}
function openRange(range) {
  pendingRange.set(m,range);
  navigate('run',{});
  nextTick(()=>pendingRange.delete(m));
}

// 只在本次空间访问的历史项里保存显示条件和定位身份，轮询后重新匹配运行版。
watch(page,entry=>{
  const saved=entry.filters.get('runPosition');
  mode.value=saved?.mode??'all';
  expanded.value=saved?.expanded??false;
  origin.value=saved?.origin??null;
  pins.value=saved?.pins??false;
  visitOrigin.value=saved?.visitOrigin??'';
  filters.value={...emptyFilters(),...saved?.filters};
  if (!props.compact && pendingRange.has(m)) reset(pendingRange.get(m));
},{immediate:true});
watch([mode,expanded,origin,pins,visitOrigin,filters],()=>{
  page.value.filters.set('runPosition',{mode:mode.value,expanded:expanded.value,origin:origin.value,
    pins:pins.value,visitOrigin:visitOrigin.value,filters:{...filters.value}});
},{deep:true,immediate:true,flush:'sync'});
const previous=computed(()=>origin.value && m.data?.items.find(row=>matchRun(row,origin.value)));
const live=computed(()=>m.phase==='LIVE');
const archive=computed(()=>!props.compact&&live.value?commitArchive(m.api.space,m.data?.commitArchive):null);
// 仅提示本次观测的非空分段，不按数量大小推定首因，也不把不同阶段相加。
function progress(row) {
  if (props.compact) return '';
  const curve=stageCurve(m.api.space,row);
  if (!curve || curve.invalid) return '';
  const latest=curve.samples.at(-1).values;
  return curve.lanes.filter(l=>latest.get(l.key)?.count>0n).map(l=>{
    const {count,age}=latest.get(l.key);
    return l.title+' '+formatCount(count)+' 条'+(age==null?'':'，最老 '+formatCount(age)+' ms');
  }).join(' · ');
}
const summary=computed(()=>summarizeRuns(m.data?.items??[],live.value,m.threshold));
const metrics=computed(()=>focusCounts(summary.value.rows));
const references=computed(()=>live.value ? (pins.value?visits.pins:visits.recent)
  .map(target=>resolveVisit(m.data.items,target)) : []);
const rows=computed(()=>props.compact?
  summary.value.rows.filter(({assessment})=>mode.value==='all'||assessment.kind===mode.value):
  filterRuns(summary.value.rows,filters.value,m.query,m.filter));
const invalidTime=computed(()=>filters.value.from && filters.value.until && filters.value.from>filters.value.until);
const visible=computed(()=>{
  if (!props.compact||expanded.value) return rows.value;
  const selected=rows.value.find(entry=>entry.row===previous.value);
  const first=rows.value.slice(0,4);
  if (selected&&!first.includes(selected)) return [selected,...first.slice(0,3)];
  return first;
});
const notice=computed(()=>{
  if (!live.value||!origin.value) return '';
  const message=targetNotice(previous.value,origin.value);
  if (message) return message;
  return rows.value.some(entry=>entry.row===previous.value)?'':'原运行已不符合当前筛选。';
});
onMounted(async()=>{
  if (!origin.value && !visitOrigin.value) return;
  // 等工作台完成换页滚动，再把键盘焦点还给原运行。轮询不抢焦点。
  await nextTick();
  (visitOrigin.value?links:list).value?.querySelector('[aria-current=true]')?.focus();
});
function open(row) {
  visitOrigin.value='';
  origin.value=runTarget(row);
  navigate('run',origin.value);
}
function revisit(target) {
  origin.value=null;
  visitOrigin.value=visitKey(target);
  navigate('run',target);
}
function timestamp(iso) {
  const time=new Date(iso);
  return new Date(time.getTime()-time.getTimezoneOffset()*60000).toISOString().slice(0,19).replace('T',' ');
}
function threshold(event) {
  const input=event.target;
  m.threshold=input.validity.valid && input.value ? input.valueAsNumber : '';
}
</script>
<template>
  <section class="observations" aria-label="运行摘要">
    <div class="obs-line">
      <h2>{{compact?'运行关注':'正式运行'}}</h2>
      <button v-if="compact" class="text-button" @click="navigate('run',{})">查询运行状态</button>
      <span class="muted" v-if="m.data">{{live?'观测时间':'最后快照'}}
        <time :datetime="m.data.observedAt" :title="m.data.observedAt">{{timestamp(m.data.observedAt)}}（本地）</time>
      </span>
      <button class="text-button" :disabled="m.loading" @click="m.refresh">{{m.loading?'查询中…':'刷新观测'}}</button>
    </div>
    <p v-if="m.phase==='DENIED'" role="alert" class="error">没有运行观测权限。</p>
    <p v-else-if="!live" role="status" class="obs-warning">
      {{m.phase==='LOADING'?'正在读取最新观测':'运行观测不可用或已停更'}}，当前状态未知。{{m.data?'以下仅为上次快照。':''}}
    </p>
    <p v-if="notice" class="obs-warning" role="status">{{notice}}</p>
    <ManagedRunQuery v-if="!compact&&m.phase!=='DENIED'" :key="m.api.space" :api="m.api"/>
    <SamplingPublication v-if="!compact&&live" :key="m.api.space" :monitor="m"
      :rows="visible.map(item=>item.row)" @locate="open"/>
    <template v-if="m.data">
      <StageExplorer v-if="!compact&&live" :monitor="monitor" @shown="showingStages=$event"/>
      <p v-if="archive?.invalid" class="obs-warning">历史曲线无法核对，请重新读取。</p>
      <CommitArchive v-else-if="archive" :archive="archive" :key="archive.archiveId"/>
      <div v-if="compact&&m.data.items.length" class="run-metrics" role="group" aria-label="按摘要查看运行">
        <button v-for="(name,id) in focusRanges" :key="id" :disabled="!live" @click="openRange(id)">
          {{name}} <strong>{{live?metrics[id]:'—'}}</strong><span aria-hidden="true">›</span>
        </button>
      </div>
      <div v-if="compact&&m.data.items.length" class="obs-modes" role="group" aria-label="按运行关注状态筛选">
        <button v-for="(name,id) in modes" :key="id" :aria-pressed="mode===id"
          @click="mode=id;expanded=false">{{name}} <b>{{live?summary.counts[id]:'—'}}</b></button>
      </div>
      <div class="obs-line obs-controls" v-if="!compact">
        <input type="search" aria-label="查询正式运行" v-model="m.query" placeholder="规则、机组、成员、运行版、节点或目标">
        <select aria-label="关注范围" v-model="filters.range">
          <option v-for="(name,id) in {...modes,...focusRanges}" :key="id" :value="id">{{name}}</option>
        </select>
        <select aria-label="按首因筛选" v-model="m.filter">
          <option value="">全部首因</option>
          <option v-for="(name,id) in causes" :key="id" :value="id">{{name}}</option>
        </select>
        <select aria-label="按实例状态筛选" v-model="filters.instance">
          <option value="">全部实例状态</option>
          <option v-for="id in instances" :key="id" :value="id">{{label(id)}}</option>
        </select>
        <select aria-label="按交付目标筛选" v-model="filters.target">
          <option value="">全部交付目标</option>
          <option v-for="id in targets" :key="id" :value="id">{{id}}</option>
        </select>
        <button class="text-button" @click="reset()">清空筛选</button>
      </div>
      <div class="obs-line run-times" v-if="!compact">
        <label>观测时间（本地） <input type="datetime-local" aria-label="观测开始时间" v-model="filters.from"></label>
        <label>至 <input type="datetime-local" aria-label="观测结束时间" v-model="filters.until"></label>
        <label>关注阈值（秒） <input type="number" min="1" max="86400" step="1" placeholder="仅显示时长"
          :value="m.threshold" @input="threshold"></label>
        <small class="muted">仅优先显示，不改变成员有效期</small>
      </div>
      <p v-if="!compact&&invalidTime" class="error" role="alert">结束时间不能早于开始时间。</p>
      <p v-else-if="!rows.length && live && (!showingStages||m.data.items.length)" class="muted">
        {{!m.data.items.length?'暂无可见运行。':compact&&mode==='issue'?'本次观测没有已核实异常。':'未匹配到运行，请调整筛选。'}}
      </p>
      <div v-if="rows.length" class="obs-runs" ref="list">
        <div class="obs-row obs-head" aria-hidden="true">
          <span>规则 / 机组</span><span>实例</span><span>计算进度</span><span>分区提交</span><span>目标交付</span><span>首因 / 节点</span>
          <span v-if="!compact">观测时间（本地）</span>
        </div>
        <button v-for="{row,assessment,priority} in visible" :key="keyOf(row)" class="obs-row"
          :aria-current="row===previous?'true':undefined" @click="open(row)">
          <span><strong>{{row.title}} · {{row.groupId}}</strong><small>{{row.operationId}} · 运行版 {{row.version}}</small>
            <small v-if="compact">{{row.graphId}} · {{row.runScope}}</small>
            <small v-else>最新发布版 {{row.latestVersion??'未知'}}</small>
            <small v-if="!assessment.expired&&row.stageCurve">{{progress(row)}}</small></span>
          <template v-if="!assessment.expired">
            <span data-label="实例">{{assessment.interrupted?'父实例 · ':''}}{{label(row.instance)}}</span>
            <span data-label="计算进度">{{label(row.calculation)}}
              <small v-if="assessment.kind==='issue'&&row.cause==='MISSING'">{{memberFacts(row.members)}}</small>
            </span>
            <span data-label="分区提交">{{label(row.commit)}}
              <small v-for="frame in row.frames" :key="frameKey(frame)">
                {{frame.partitionId}} · {{row.commit==='NOT_COMMITTED'?'此前':''}}序号 {{frame.commitSeq}}
              </small>
            </span>
            <span data-label="目标交付">{{deliveryLabel(row.delivery)}}
              <small v-if="row.deliveryBacklog!=null">待结清 {{row.deliveryBacklog}} 笔</small>
              <small v-for="item in row.deliveries" :key="item.effectId">{{item.targetId}} · {{deliveryLabel(item.state)}}</small>
            </span>
          </template>
          <span v-else class="obs-outdated muted">当前状态未知
            <small>{{row.eventExpired?'原事件已失效':'最后快照'}} · {{row.observedAt}}</small>
            <small v-if="!live&&row.cause==='NONE'&&row.reason">快照记录 · {{row.reason}}</small>
          </span>
          <span class="run-cause" :class="{'obs-fail':assessment.kind==='issue'&&row.cause==='FAILED',
            'obs-wait':assessment.kind==='issue'&&row.cause!=='FAILED'}">
            <strong v-if="!assessment.expired">{{assessment.title}}</strong> {{assessment.node?.operatorType}}
            <small v-if="assessment.node">{{row.nodeId}}</small>
            <small v-if="assessment.reason">{{assessment.reason}}</small>
            <small v-if="assessment.kind==='none'">{{row.reason}}</small>
            <small v-if="compact&&row.eventId">事件 {{row.eventId}}</small>
            <small v-if="assessment.kind==='issue'&&row.waitMillis!=null">{{priority?'优先关注 · ':''}}等待 {{row.waitMillis}} ms</small>
          </span>
          <time v-if="!compact" :datetime="row.observedAt" :title="row.observedAt">{{timestamp(row.observedAt)}}</time>
        </button>
      </div>
      <button v-if="compact&&rows.length>4" class="text-button" :aria-expanded="expanded" @click="expanded=!expanded">
        {{expanded?'收起运行':'查看全部 '+rows.length+' 条运行'}}
      </button>
      <div v-if="compact&&live&&(visits.recent.length||visits.pins.length)" ref="links" class="run-visits">
        <div class="obs-modes" role="group" aria-label="本次会话的运行位置">
          <button :aria-pressed="!pins" @click="pins=false">最近查看的运行</button>
          <button :aria-pressed="pins" @click="pins=true">运行收藏</button>
          <small>仅本次会话保留</small>
        </div>
        <p v-if="!references.length" class="muted">在运行诊断中收藏节点，可从这里返回原版本。</p>
        <div v-for="{target,row,warning} in references" :key="visitKey(target)" class="obs-line">
          <button v-if="row" class="text-button" :aria-current="visitKey(target)===visitOrigin?'true':undefined"
            @click="revisit(target)">
            {{row.title}} · {{row.groupId}} · 运行版 {{target.version}} <template v-if="target.node">· {{target.node}}</template>
            <template v-if="target.event"> · 事件 {{target.event}}</template>
          </button>
          <span v-else class="muted">{{warning}}</span>
          <button v-if="pins" class="text-button" @click="visits.toggle(target)">移除收藏</button>
        </div>
      </div>
    </template>
  </section>
</template>
<style scoped>
.run-metrics {
  display:grid;grid-template-columns:repeat(3,minmax(0,1fr));margin-top:12px;
  background:var(--raised);border-radius:6px;padding:10px 0;
}
.run-metrics button {
  display:flex;align-items:center;gap:12px;padding:4px 16px;text-align:left;
  border:0;border-radius:0;background:transparent;min-width:0;
}
.run-metrics button+button {border-left:1px solid var(--line)}
.run-metrics strong {margin-left:auto;font-size:21px}
.run-metrics span {color:var(--cyan);font-size:20px}
.run-metrics button:hover:enabled,.run-metrics button:focus-visible {color:var(--cyan);background:var(--tint)}
.run-visits .obs-modes {align-items:center}
.run-visits small,.run-visits .obs-line button+button {margin-left:auto}
.run-visits .obs-line {margin-top:6px}
.run-visits button {text-align:left;overflow-wrap:anywhere;scroll-margin-block:12px calc(var(--bottom,0px) + 12px)}
.run-times {margin-top:10px}
.run-times input[type=number] {width:9em}
.run-times input,.obs-controls select {max-width:100%}
.obs-row time {font-size:13px;color:var(--muted)}
@media(min-width:1101px) {
  .run-workspace .obs-row {grid-template-columns:1.65fr .7fr .76fr 1fr 1.24fr 1.55fr 1fr}
}
@media(max-width:1100px) {
  .obs-row time {grid-column:1/-1}
  .obs-row time::before {content:'观测时间（本地） '}
  button.obs-row .run-cause {grid-area:1/3/2/5}
}
@media(max-width:640px) {
  .run-metrics {padding:6px 0}
  .run-metrics button {flex-direction:column;padding:4px;gap:3px;font-size:13px;text-align:center}
  .run-metrics strong {margin:0;font-size:18px}
  .run-metrics span {display:none}
  .run-times label {display:flex;width:100%;align-items:center;justify-content:space-between;flex-wrap:wrap}
}
</style>
