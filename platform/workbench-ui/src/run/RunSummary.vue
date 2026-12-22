<script setup>
import {computed} from 'vue';
import {attention,causes,causeLabel,deliveryLabel,keyOf,label} from './diagnostics.js';
import {matchRun,targetNotice,runTarget} from '../home/run-target.js';
import {useWorkspace} from '../shell/workspace.js';

const props=defineProps({monitor:{type:Object,required:true},compact:Boolean,origin:Object});
const {navigate}=useWorkspace();
const m=props.monitor;
// 从详情返回时，以完整实例身份核对原事件，不把同名机组的新事件当作恢复。
const previous=computed(()=>props.origin&&m.data?.items.find(row=>matchRun(row,props.origin)));
const notice=computed(()=>props.origin&&m.phase==='LIVE'?targetNotice(previous.value,props.origin):'');
const rows=computed(()=>{
  const term=m.query.trim().toLowerCase();
  const list=(m.data?.items??[]).filter(row=>props.compact || ((!m.filter||row.cause===m.filter) &&
    [row.graphId,row.title,row.operationId,row.groupId,row.nodeId,...row.nodes.flatMap(n=>[n.nodeId,n.operatorType])]
      .some(v=>v?.toLowerCase().includes(term))));
  list.sort((a,b)=>Number(attention(b,m.threshold))-Number(attention(a,m.threshold)));
  if(previous.value&&list.indexOf(previous.value)>=4)
    return [previous.value,...list.filter(row=>row!==previous.value)];
  return list;
});
function open(row) {
  navigate('run',runTarget(row));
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
      <span class="muted" v-if="m.data">{{m.phase==='LIVE'?'观测时间':'最后快照'}} {{m.data.observedAt}}</span>
      <button class="text-button" :disabled="m.loading" @click="m.refresh">{{m.loading?'查询中…':'刷新观测'}}</button>
    </div>
    <p v-if="m.phase==='DENIED'" role="alert" class="error">没有运行观测权限。</p>
    <p v-else-if="m.phase!=='LIVE'" role="status" class="obs-warning">
      {{m.phase==='LOADING'?'正在读取最新观测':'运行观测不可用或已停更'}}，当前状态未知。{{m.data?'以下仅为上次快照。':''}}
    </p>
    <p v-if="notice" class="obs-warning" role="status">{{notice}}</p>
    <template v-if="m.data">
      <div class="obs-line obs-controls" v-if="!compact">
        <input type="search" aria-label="查询正式运行" v-model="m.query" placeholder="规则、机组、节点或操作 ID">
        <select aria-label="按首因筛选" v-model="m.filter">
          <option value="">全部首因</option>
          <option v-for="(name,id) in causes" :key="id" :value="id">{{name}}</option>
        </select>
        <label>关注阈值（秒） <input type="number" min="1" max="86400" step="1" placeholder="仅显示时长"
          :value="m.threshold" @input="threshold"></label>
        <small class="muted">仅优先显示，不改变成员有效期</small>
      </div>
      <p v-if="!rows.length && m.phase==='LIVE'" class="muted">{{m.data.items.length?'未匹配到运行，请调整筛选。':'暂无可见运行。'}}</p>
      <div v-if="rows.length" class="obs-runs">
        <div class="obs-row obs-head" aria-hidden="true">
          <span>规则 / 机组</span><span>实例</span><span>计算</span><span>提交</span><span>交付</span><span>首因 / 节点</span>
        </div>
        <button v-for="row in compact?rows.slice(0,4):rows" :key="keyOf(row)" class="obs-row" @click="open(row)">
          <span><strong>{{row.title}} · {{row.groupId}}</strong><small>{{row.operationId}} · 运行版 {{row.version}}</small>
            <small v-if="compact">{{row.graphId}} · {{row.runScope}}</small>
            <small v-else>最新发布版 {{row.latestVersion??'未知'}}</small></span>
          <span data-label="实例">{{label(row.instance)}}</span>
          <span data-label="计算">{{label(row.calculation)}}</span>
          <span data-label="提交">{{label(row.commit)}}</span>
          <span data-label="交付">{{deliveryLabel(row.delivery)}}</span>
          <span :class="{'obs-fail':row.cause==='FAILED','obs-wait':row.cause!=='FAILED'&&row.cause!=='NONE'}">
            <strong>{{causeLabel(row)}}</strong> {{row.nodes.find(n=>n.nodeId===row.nodeId)?.operatorType}}
            <small v-if="row.nodeId">{{row.nodeId}}</small>
            <template v-if="compact">
              <small>{{row.reason}}</small>
              <small v-if="row.eventId">事件 {{row.eventId}} <strong v-if="row.eventExpired&&!notice">原事件已失效</strong></small>
            </template>
            <small v-if="row.waitMillis!=null">{{attention(row,m.threshold)?'优先关注 · ':''}}等待 {{row.waitMillis}} ms</small>
          </span>
        </button>
      </div>
    </template>
  </section>
</template>
