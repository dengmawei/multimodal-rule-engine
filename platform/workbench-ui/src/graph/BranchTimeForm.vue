<script setup>
import {computed,ref} from 'vue';
import {modeNames,progressNames,timeNames,timeMode,timeError} from './branch-time.js';

const props=defineProps({context:{type:Object,required:true},value:Object,writable:Boolean,titleOf:Function,graph:Object});
const emit=defineEmits(['apply','locate']);
// 选择只暂存在本表单。父层按修订重建，应用时再次校验能力后一次写入画布历史。
const source=ref(props.value?.timeSource??props.context.sources[0].timeSource);
const mode=ref(props.value?timeMode(props.value):'NOW');
const wait=ref(props.value?.waitMillis==='0'?'':props.value?.waitMillis??'');
const selected=computed(()=>props.context.sources.find(s=>s.timeSource===source.value));
const next=computed(()=>({timeSource:source.value,policy:mode.value==='STRICT'?'STRICT':'TIMELY',
  waitMillis:mode.value==='NOW'?'0':wait.value}));
const error=computed(()=>timeError(props.context,next.value)||
  (mode.value==='DELAY'&&wait.value==='0'?'延迟时间须大于零。':''));
function from(edge){return props.graph.nodes.find(n=>n.nodeId===edge.from.nodeId);}
</script>

<template>
  <form class="branch-time" aria-label="分支时间" @submit.prevent="!error&&writable&&emit('apply',next)">
    <h3>分支时间</h3>
    <label>时间依据
      <select v-model="source" :disabled="!writable">
        <option v-for="s in context.sources" :key="s.timeSource" :value="s.timeSource">{{timeNames[s.timeSource]}}</option>
      </select>
    </label>
    <label>结算方式
      <select v-model="mode" :disabled="!writable">
        <option v-for="(name,id) in modeNames" :key="id" :value="id"
          :disabled="id!=='NOW'&&(context.maxWaitMillis==='0'||(id==='STRICT'&&!selected?.trusted))">{{name}}</option>
      </select>
    </label>
    <label v-if="mode!=='NOW'">{{mode==='STRICT'?'最长等待':'延迟收集'}}（毫秒）
      <input v-model="wait" inputmode="numeric" maxlength="19" :disabled="!writable" :placeholder="'上限 '+context.maxWaitMillis">
    </label>
    <p v-if="mode==='STRICT'">进度到达即可结算，仍需核对覆盖。超时标记未确认，不推进进度。</p>
    <p v-else>按运行时钟{{mode==='DELAY'?'延迟后':'到点'}}截止，只计已接管数据，无法保证完整。</p>
    <strong>来源进度</strong>
    <div v-for="{edge,progress} in selected?.dependencies" :key="edge.edgeId">
      <button type="button" class="text-button" :disabled="!from(edge)"
        @click="emit('locate',{...from(edge),focusPort:edge.from.portId})">{{from(edge)?titleOf(from(edge)):edge.from.nodeId}} / {{edge.from.portId}}</button>
      · {{progressNames[progress]}}
    </div>
    <div v-for="p in selected?.missing" :key="p.portId">缺少输入 · {{p.portId}}</div>
    <p v-if="error" class="error" role="alert">{{error}}</p>
    <p v-else-if="!selected?.trusted" class="approval-hint">缺少可信进度，无法选择完整性优先。</p>
    <button class="secondary" :disabled="!writable||!!error">应用分支时间</button>
  </form>
</template>

<style scoped>
.branch-time{border-block:1px solid var(--line);padding-bottom:12px;margin:12px 0;font-size:13px;line-height:1.55;overflow-wrap:anywhere}
.branch-time p{margin:8px 0}
.branch-time .text-button{font-size:inherit;white-space:normal;text-align:left;overflow-wrap:anywhere}
.branch-time .secondary{margin-top:8px;width:100%}
</style>
