<script setup>
import {onBeforeUnmount,onMounted,ref,shallowRef,watch} from 'vue';
import {readFailure} from '../shared/interaction.js';
import {period} from '../shared/window-evidence.js';
import AttemptReceipt from '../shared/AttemptReceipt.vue';
import WindowResult from '../shared/WindowResult.vue';
import DiagnosticCapture from './DiagnosticCapture.vue';
import {readOriginal} from './stage-progress.js';

const props=defineProps({monitor:Object,entry:Object,latest:Boolean});
const emit=defineEmits(['denied','close']);
const {window:w,compute}=props.entry.progress;
const c=w.context;
const row={operationId:c.runId,runScope:c.runId,groupId:c.objectId,graphId:c.graph.graphId,
  version:compute.version,ownerEpoch:compute.ownerEpoch,eventId:c.eventId};
const panel=ref(null),frame=shallowRef(null),failed=ref(false);
const lifetime=new AbortController();
let loading=false;
// 受限读数须独立复核样本权限。概况轮询成功不能替代原窗口授权，切点时销毁取样和迟到回执。
async function refresh() {
  if (loading||failed.value) return;
  loading=true;
  try {
    const answer=await readOriginal(props.monitor.api,w,lifetime.signal);
    if (!lifetime.signal.aborted) frame.value=answer;
  } catch (e) {
    if (lifetime.signal.aborted) return;
    frame.value=null;
    if (readFailure(e)==='DENIED') emit('denied');
    else failed.value=true;
  } finally {loading=false;}
}
watch(()=>props.monitor.data,refresh,{immediate:true});
onMounted(()=>panel.value.focus());
onBeforeUnmount(()=>lifetime.abort());
</script>
<template>
  <section class="original" aria-label="原节点证据" tabindex="-1" ref="panel">
    <div class="obs-line">
      <h3>节点 {{c.nodeId}} · 事件 {{c.eventId}} · {{period(c)}}</h3>
      <button @click="emit('close')">返回分段进度</button>
    </div>
    <p v-if="failed" role="alert" class="obs-warning">无法核实原时刻证据，未切换至其他修订或事件。</p>
    <template v-else-if="frame">
      <p>图修订 {{c.graph.graphRevision}} · 运行 {{c.runId}} · {{c.observedAtMillis}} ms ·
        {{w.computation==='COMMITTED'?'计算已提交':w.computation==='NOT_COMMITTED'?'计算未提交':'尚未观测到提交'}}</p>
      <WindowResult :frame="frame"/>
      <DiagnosticCapture v-if="latest" :monitor="monitor" :row="row" :node="c" limited @denied="emit('denied')"/>
      <small v-else>历史截面仅供核对，限时取样只面向最新登记。</small>
      <AttemptReceipt v-for="a in w.attempts" :key="a.original.effectId" :client="monitor.api.client"
        :context="c" :row="a" :signal="lifetime.signal" @denied="emit('denied')"/>
    </template>
    <p v-else>正在核实原事件…</p>
  </section>
</template>
<style scoped>
.original {margin-top:12px;background:var(--raised);padding:16px;scroll-margin:16px}
.original h3 {margin-right:auto}
</style>
