<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {readSampling,locateSampling} from './sampling-publication.js';

const props=defineProps({monitor:Object,rows:Array});
defineEmits(['locate']);
const graph=ref(''),rev=ref(''),request=ref(''),panel=ref(null);
const result=shallowRef(null),busy=ref(false),error=ref('');
const receipt=computed(()=>result.value?.receipt);
const target=computed(()=>locateSampling(result.value,props.rows));
const phases={CONFIRMED:'已确认',REJECTED:'已拒绝',PENDING:'结果待核实'};
let task;
function clear(){
  task?.abort();
  task=null;
  result.value=null;
  error.value='';
  busy.value=false;
}
watch([graph,rev,request,()=>props.monitor.api],clear,{flush:'sync'});
onBeforeUnmount(clear);

async function query(){
  clear();
  const {signal}=task=new AbortController();
  busy.value=true;
  try{
    const value=await readSampling(props.monitor.api,graph.value,rev.value,request.value,signal);
    if(!signal.aborted)result.value=value;
  }catch(e){
    if(signal.aborted)return;
    if(e.status===403&&e.code==='SAMPLING_PUBLICATION_DENIED')error.value='该采样修订缺少发布许可。';
    else if(e.status===403&&e.code==='METER_PUBLICATION_DENIED')error.value='该计量修订缺少发布许可。';
    else if(e.status===401||e.status===403)error.value='无权核对该采样修订或命令。';
    else if(e.status===409)error.value='未取得可用的原修订计划，请核对保存版本和审批。';
    else error.value='无法核对采样记录，请核对标识和原请求号。未查到结果不能重发命令。';
  }finally{
    if(!signal.aborted)busy.value=false;
  }
}
</script>

<template>
  <details ref="panel" class="sampling-check" @toggle="!panel?.open&&clear()">
    <summary>采样发布与启动查证</summary>
    <section aria-label="采样发布查证">
      <form @submit.prevent="query">
        <label>采样规则标识<input v-model="graph" maxlength="128" autocomplete="off"></label>
        <label>保存修订<input v-model="rev" inputmode="numeric" maxlength="19" autocomplete="off"></label>
        <label>原命令请求号（可选）<input v-model="request" maxlength="128" autocomplete="off"></label>
        <button class="secondary" :disabled="!graph||!rev||busy">核对采样修订</button>
      </form>
      <p class="muted">只读核对原修订的发布计划和命令，不修改草稿，不触发发布或启动。</p>
      <p v-if="busy" role="status">核对采样计划中…</p>
      <p v-if="error" role="alert" class="obs-warning">{{error}}</p>
      <div v-if="result" role="status">
        <strong>修订 R{{result.plan.graphRevision}} · 已取得获准计划</strong>
        <p v-if="receipt">
          原请求 {{receipt.requestId}} · {{receipt.action==='PUBLISH'?'发布':'启动'}}{{phases[receipt.phase]}}
          <span v-if="receipt.revision"> · 决定时控制修订 {{receipt.revision}}</span>
          <span v-if="receipt.action==='START'&&receipt.effectiveOperation"> · 启动实例 {{receipt.effectiveOperation}}</span>
        </p>
        <p>当前控制修订 {{result.status.controlRevision}} ·
          {{result.published?'已发布版 '+result.status.published.version:'当前发布版未匹配'}} ·
          {{result.running?'实例版本 '+result.status.run.version:'当前实例未匹配'}}</p>
        <button v-if="target" class="secondary" @click="$emit('locate',target)">查看对应运行</button>
        <span v-else-if="result.running" class="obs-warning">当前列表没有可核对的原运行，请检查筛选和最新观测。</span>
      </div>
    </section>
  </details>
</template>

<style scoped>
.sampling-check{margin:.65rem 0;padding:.7rem 1rem;border:1px solid var(--line);border-radius:.5rem;overflow-wrap:anywhere}
summary{cursor:pointer;color:var(--cyan);font-weight:600}
form{display:flex;flex-wrap:wrap;align-items:end;gap:.7rem;margin-top:1rem}
label{display:grid;gap:.3rem;max-width:100%}
input{width:14rem;max-width:100%;min-width:0}
p{margin:.6rem 0}
</style>
