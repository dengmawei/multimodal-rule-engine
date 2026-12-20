<script setup>
import {computed} from 'vue';
import {attention,causes,causeLabel,deliveryLabel,keyOf,label} from './diagnostics.js';
import {useWorkspace} from '../shell/workspace.js';

const props=defineProps({monitor:{type:Object,required:true},compact:Boolean});
const {navigate}=useWorkspace();
const m=props.monitor;
const rows=computed(()=>{
  const term=m.query.trim().toLowerCase();
  const list=(m.data?.items??[]).filter(row=>props.compact || ((!m.filter||row.cause===m.filter) &&
    [row.graphId,row.title,row.operationId,row.groupId,row.nodeId,...row.nodes.map(n=>n.nodeId)]
      .some(v=>v?.toLowerCase().includes(term))));
  return list.sort((a,b)=>Number(attention(b,m.threshold))-Number(attention(a,m.threshold)));
});
function open(row) {
  navigate('run',{operation:row.operationId,group:row.groupId,node:row.nodeId});
}
function threshold(event) {
  const input=event.target;
  m.threshold=input.validity.valid && input.value ? input.valueAsNumber : '';
}
</script>
<template>
  <section class="observations" aria-label="运行摘要">
    <div class="obs-line">
      <h2>{{compact?'运行摘要':'正式运行'}}</h2>
      <span class="muted" v-if="m.data">{{m.phase==='LIVE'?'观测时间':'最后快照'}} {{m.data.observedAt}}</span>
      <button class="text-button" :disabled="m.loading" @click="m.refresh">{{m.loading?'查询中…':'刷新观测'}}</button>
    </div>
    <p v-if="m.phase==='DENIED'" role="alert" class="error">没有运行观测权限。</p>
    <p v-else-if="m.phase!=='LIVE'" role="status" class="obs-warning">
      {{m.phase==='LOADING'?'正在读取最新观测':'运行观测不可用或已停更'}}，当前状态未知。{{m.data?'以下仅为上次快照。':''}}
    </p>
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
      <p v-if="!rows.length" class="muted">{{m.data.items.length?'未匹配到运行，请调整筛选。':'暂无可见运行。'}}</p>
      <div v-else class="obs-runs">
        <div class="obs-row obs-head" aria-hidden="true">
          <span>规则 / 机组</span><span>实例</span><span>计算</span><span>提交</span><span>交付</span><span>首因 / 节点</span>
        </div>
        <button v-for="row in compact?rows.slice(0,4):rows" :key="keyOf(row)" class="obs-row" @click="open(row)">
          <span><strong>{{row.title}} · {{row.groupId}}</strong><small>{{row.operationId}} · {{row.version}}</small></span>
          <span data-label="实例">{{label(row.instance)}}</span>
          <span data-label="计算">{{label(row.calculation)}}</span>
          <span data-label="提交">{{label(row.commit)}}</span>
          <span data-label="交付">{{deliveryLabel(row.delivery)}}</span>
          <span :class="{'obs-fail':row.cause==='FAILED','obs-wait':row.cause!=='FAILED'&&row.cause!=='NONE'}">
            <strong>{{causeLabel(row)}}</strong> {{row.nodeId}}
            <small v-if="row.waitMillis!=null">{{attention(row,m.threshold)?'优先关注 · ':''}}等待 {{row.waitMillis}} ms</small>
          </span>
        </button>
      </div>
    </template>
  </section>
</template>
