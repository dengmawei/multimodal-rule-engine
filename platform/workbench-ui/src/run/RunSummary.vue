<script setup>
import {computed,nextTick,onMounted,ref,watch} from 'vue';
import {causes,deliveryLabel,frameKey,keyOf,label} from './diagnostics.js';
import {matchRun,targetNotice,runTarget} from '../home/run-target.js';
import {summarizeRuns} from '../home/run-summary.js';
import {useWorkspace} from '../shell/workspace.js';

const props=defineProps({monitor:{type:Object,required:true},compact:Boolean});
const {navigate,page}=useWorkspace();
const m=props.monitor;
const modes={all:'全部运行',issue:'已核实异常',unknown:'状态未知'};
const mode=ref('all'),expanded=ref(false),origin=ref(null);
const list=ref(null);

// 只在本次空间访问的历史项里保存显示条件和定位身份，轮询后重新匹配运行版。
watch(page,entry=>{
  const saved=entry.filters.get('runPosition');
  mode.value=saved?.mode??'all';
  expanded.value=saved?.expanded??false;
  origin.value=saved?.origin??null;
},{immediate:true});
watch([mode,expanded,origin],()=>{
  page.value.filters.set('runPosition',{mode:mode.value,expanded:expanded.value,origin:origin.value});
},{flush:'sync'});
const previous=computed(()=>origin.value && m.data?.items.find(row=>matchRun(row,origin.value)));
const live=computed(()=>m.phase==='LIVE');
const summary=computed(()=>summarizeRuns(m.data?.items??[],live.value,m.threshold));
const rows=computed(()=>{
  const term=m.query.trim().toLowerCase();
  return summary.value.rows.filter(({row,assessment})=>{
    if (props.compact) return mode.value==='all'||assessment.kind===mode.value;
    if (m.filter && (assessment.kind!=='issue'||row.cause!==m.filter)) return false;
    return [row.graphId,row.title,row.operationId,row.groupId,row.version,row.runScope,row.nodeId,
      ...row.nodes.flatMap(n=>[n.nodeId,n.operatorType]),...row.deliveries.map(d=>d.targetId)]
      .some(v=>v?.toLowerCase().includes(term));
  });
});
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
  if (!origin.value) return;
  // 等工作台完成换页滚动，再把键盘焦点还给原运行。轮询不抢焦点。
  await nextTick();
  list.value?.querySelector('[aria-current=true]')?.focus();
});
function open(row) {
  origin.value=runTarget(row);
  navigate('run',origin.value);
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
      <span class="muted" v-if="m.data">{{live?'观测时间':'最后快照'}} {{m.data.observedAt}}</span>
      <button class="text-button" :disabled="m.loading" @click="m.refresh">{{m.loading?'查询中…':'刷新观测'}}</button>
    </div>
    <p v-if="m.phase==='DENIED'" role="alert" class="error">没有运行观测权限。</p>
    <p v-else-if="!live" role="status" class="obs-warning">
      {{m.phase==='LOADING'?'正在读取最新观测':'运行观测不可用或已停更'}}，当前状态未知。{{m.data?'以下仅为上次快照。':''}}
    </p>
    <p v-if="notice" class="obs-warning" role="status">{{notice}}</p>
    <template v-if="m.data">
      <div v-if="compact&&m.data.items.length" class="obs-modes" role="group" aria-label="按运行关注状态筛选">
        <button v-for="(name,id) in modes" :key="id" :aria-pressed="mode===id"
          @click="mode=id;expanded=false">{{name}} <b>{{live?summary.counts[id]:'—'}}</b></button>
      </div>
      <div class="obs-line obs-controls" v-if="!compact">
        <input type="search" aria-label="查询正式运行" v-model="m.query" placeholder="规则、机组、运行版、节点、目标或操作 ID">
        <select aria-label="按首因筛选" v-model="m.filter">
          <option value="">全部首因</option>
          <option v-for="(name,id) in causes" :key="id" :value="id">{{name}}</option>
        </select>
        <label>关注阈值（秒） <input type="number" min="1" max="86400" step="1" placeholder="仅显示时长"
          :value="m.threshold" @input="threshold"></label>
        <small class="muted">仅优先显示，不改变成员有效期</small>
      </div>
      <p v-if="!rows.length && live" class="muted">{{m.data.items.length?'未匹配到运行，请调整筛选。':'暂无可见运行。'}}</p>
      <div v-if="rows.length" class="obs-runs" ref="list">
        <div class="obs-row obs-head" aria-hidden="true">
          <span>规则 / 机组</span><span>实例</span><span>计算进度</span><span>分区提交</span><span>目标交付</span><span>首因 / 节点</span>
        </div>
        <button v-for="{row,assessment,priority} in visible" :key="keyOf(row)" class="obs-row"
          :aria-current="row===previous?'true':undefined" @click="open(row)">
          <span><strong>{{row.title}} · {{row.groupId}}</strong><small>{{row.operationId}} · 运行版 {{row.version}}</small>
            <small v-if="compact">{{row.graphId}} · {{row.runScope}}</small>
            <small v-else>最新发布版 {{row.latestVersion??'未知'}}</small></span>
          <template v-if="!assessment.expired">
            <span data-label="实例">{{label(row.instance)}}</span>
            <span data-label="计算进度">{{label(row.calculation)}}</span>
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
            <small v-if="!live&&row.cause==='NONE'">{{row.reason}}</small>
          </span>
          <span :class="{'obs-fail':assessment.kind==='issue'&&row.cause==='FAILED',
            'obs-wait':assessment.kind==='issue'&&row.cause!=='FAILED'}">
            <strong v-if="!assessment.expired">{{assessment.title}}</strong> {{assessment.node?.operatorType}}
            <small v-if="assessment.node">{{row.nodeId}}</small>
            <small v-if="assessment.reason">{{assessment.reason}}</small>
            <small v-if="compact&&assessment.kind==='none'">{{row.reason}}</small>
            <small v-if="compact&&row.eventId">事件 {{row.eventId}}</small>
            <small v-if="assessment.kind==='issue'&&row.waitMillis!=null">{{priority?'优先关注 · ':''}}等待 {{row.waitMillis}} ms</small>
          </span>
        </button>
      </div>
      <button v-if="compact&&rows.length>4" class="text-button" :aria-expanded="expanded" @click="expanded=!expanded">
        {{expanded?'收起运行':'查看全部 '+rows.length+' 条运行'}}
      </button>
    </template>
  </section>
</template>
