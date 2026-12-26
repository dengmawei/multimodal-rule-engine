<script setup>
import {onBeforeUnmount,ref,shallowRef} from 'vue';
import {readFailure} from './interaction.js';
import {lookupAttempt,seconds} from './window-evidence.js';
import StateLabel from './StateLabel.vue';

const props=defineProps({client:Object,context:Object,row:Object,signal:AbortSignal});
const emit=defineEmits(['denied']);
const busy=ref(false),answer=shallowRef(null),unknown=ref(false);
const lifetime=new AbortController();
onBeforeUnmount(()=>lifetime.abort());
async function lookup(){
  if(busy.value||props.signal.aborted)return;
  const signal=AbortSignal.any([lifetime.signal,props.signal]);
  busy.value=true;
  unknown.value=false;
  try{
    const next=await lookupAttempt(props.client,props.context,props.row,signal);
    if(!signal.aborted)answer.value=next;
  }catch(cause){
    if(signal.aborted)return;
    if(readFailure(cause)==='DENIED')emit('denied');
    else unknown.value=true;
  }finally{
    if(!signal.aborted)busy.value=false;
  }
}
</script>
<template>
  <article>
    <div>
      <strong>目标 {{row.original.targetId}}</strong>
      <StateLabel :state="row.receipt"/>
      <span v-if="row.confirmedAtMillis!=null">第 {{seconds(row.confirmedAtMillis)}}</span>
    </div>
    <p>原尝试 {{row.original.attemptId}} · 已发送 {{row.sendCount}} 次</p>
    <details v-if="row.allowedAction==='LOOKUP_ATTEMPT'">
      <summary>查看原请求身份</summary>
      <p>运行 {{row.original.runId}} · 绑定修订 {{row.original.bindingRevision}} · 效果 {{row.original.effectId}}</p>
    </details>
    <button v-if="row.allowedAction==='LOOKUP_ATTEMPT'&&answer?.receipt!=='CONFIRMED'"
      :disabled="busy" class="primary" @click="lookup">
      {{busy?'查证中…':'查证原尝试 '+row.original.attemptId}}
    </button>
    <p v-if="unknown" role="alert">查证未完成，回执仍未知。可再次查询原尝试，未重发。</p>
    <p v-else-if="answer" role="status">查证结果　<StateLabel :state="answer.receipt"/>
      <template v-if="answer.confirmedAtMillis!=null"> · 第 {{seconds(answer.confirmedAtMillis)}}</template>
      · 发送 {{answer.sendCount}} 次
    </p>
  </article>
</template>
<style scoped>
article{border-top:1px solid var(--line);margin-top:14px;padding-top:14px;overflow-wrap:anywhere}
div{display:flex;flex-wrap:wrap;gap:12px;align-items:center}
p{margin:6px 0;color:var(--muted)}
[role=alert]{color:var(--amber)}
</style>
