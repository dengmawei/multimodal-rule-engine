<script setup>
import {computed,onBeforeUnmount,ref,watch} from 'vue';
import DiagnosticCapture from './DiagnosticCapture.vue';
import {verdictLabel} from '../graph/trial-report.js';
import {deliveryLabel} from './diagnostics.js';
import {captureKey,comparePairs,readPair} from './node-samples.js';

const props=defineProps({row:Object,node:Object,monitor:Object});
const emit=defineEmits(['locate']);
const edges=computed(()=>props.row.edges.filter(e=>
  e.from.nodeId===props.node.nodeId||e.to.nodeId===props.node.nodeId));
const authorized=computed(()=>props.monitor.phase==='LIVE' && props.node.samplingAllowed===true &&
  props.node.captureAvailable==null);
const key=computed(()=>authorized.value?captureKey(props.monitor.api.space,props.row,props.node):null);
const pairs=ref([]),active=ref(false),warning=ref(''),finished=ref(false);
const summary=ref(null);
const verdict=computed(()=>summary.value?.verdict??comparePairs(pairs.value,!!warning.value));
let timer,deadline;

function stop(message='') {
  active.value=false;
  finished.value=true;
  if (message) warning.value=message;
}
// 到期只留下本页汇总结论，清除位置和读数。后续失权或切换身份再清除结论。
function expire() {
  clearTimeout(timer);
  stop();
  summary.value={verdict:verdict.value,count:pairs.value.length};
  pairs.value=[];
}
function clear() {
  clearTimeout(timer);
  summary.value=null;
  stop();
  pairs.value=[];
  finished.value=false;
  warning.value='';
}
function collect() {
  if (!active.value) return;
  if (performance.now()>=deadline) return expire();
  try {
    const pair=readPair(props.row,props.node);
    if (!pair) {
      warning.value='部分观测未提供样本。';
      return;
    }
    const last=pairs.value.at(-1);
    if (last?.position===pair.position) {
      if (last.inputDigest!==pair.inputDigest||last.value!==pair.value||last.unit!==pair.unit||
          last.candidate!==pair.candidate||last.status!==pair.status||
          last.scope!==pair.scope||last.operation!==pair.operation) stop('同一位置的样本发生变化。');
      return;
    }
    pairs.value.push(pair);
    if (pairs.value.length===8) stop('已达到取样上限，覆盖可能不完整。');
  } catch {
    stop('无法核对样本身份。');
  }
}
// 旁路读取当前页已获授权的投影，不追加请求或暂停轮询。授权、节点或运行变化即释放内存。
function start() {
  if (!authorized.value||active.value) return;
  clear();
  active.value=true;
  deadline=performance.now()+15000;
  timer=setTimeout(expire,15000);
  collect();
}
watch(key,clear);
watch(()=>props.row,collect);
onBeforeUnmount(clear);
</script>
<template>
  <section aria-label="节点证据" class="node-proof">
    <div class="obs-line">
      <h3>{{node.operatorType}} · {{node.nodeId}}</h3>
      <strong>{{deliveryLabel(node.state)}}</strong>
      <strong v-if="node.state==='NORMAL'&&node.reading" class="reading">{{node.reading.value}} {{node.reading.unit}}</strong>
      <span v-if="node.state==='WAITING_PERIOD'">下次计划 {{node.nextDueAt??'未知'}} · 尚未到发送时间</span>
      <span v-if="node.reason">{{node.reason}}</span>
    </div>
    <div v-for="edge in edges" :key="edge.edgeId" class="obs-line route">
      <span>{{edge.to.nodeId===node.nodeId?'输入':'输出'}}</span>
      <button class="text-button" @click="emit('locate',edge.from.nodeId)">{{edge.from.nodeId}} / {{edge.from.portId}}</button>
      →
      <button class="text-button" @click="emit('locate',edge.to.nodeId)">{{edge.to.nodeId}} / {{edge.to.portId}}</button>
    </div>
    <p v-if="!edges.length" class="muted">未提供端口连线</p>
    <DiagnosticCapture v-if="node.captureAvailable===true&&node.samplingAllowed!==false" :key="captureKey(monitor.api.space,row,node)"
      :monitor="monitor" :row="row" :node="node"/>
    <div v-else class="obs-line sampling">
      <button v-if="!active" :disabled="!authorized" @click="start">限时取样</button>
      <button v-else @click="stop('已提前停止。')">停止取样</button>
      <button v-if="finished" class="text-button" @click="clear">清除样本</button>
      <small v-if="monitor.phase!=='LIVE'">仅实时观测可取样</small>
      <small v-else-if="!authorized">服务未授予此节点取样权限</small>
      <small v-else>只读跟随 15 秒，最多 8 条。仅在本页对比，不外发。</small>
    </div>
    <template v-if="active||finished">
      <p role="status" :class="{'obs-wait':finished&&verdict==='INCONCLUSIVE','obs-fail':finished&&verdict==='FAILED'}">
        <strong>短样本隔离对比 · {{active?'取样中':verdictLabel[verdict]}} · {{summary?.count??pairs.length}} 条</strong>
        <span v-if="summary"> · 已到期，样本已清除</span>
        <span v-if="warning" class="obs-wait">{{warning}}</span>
      </p>
      <small v-if="finished&&verdict==='INCONCLUSIVE'">需至少两个连续位置、完整成员、同一隔离运行及每条断言和释放证明。</small>
      <div v-if="pairs.length" class="values">
        <strong>位置</strong><strong>运行 {{row.version}}</strong><strong>隔离 {{row.latestVersion??'未知'}}</strong><strong>单条结论</strong>
        <template v-for="(pair,i) in pairs" :key="i">
          <span>{{pair.position}}</span><span>{{pair.value??'—'}} {{pair.unit}}</span>
          <span>{{pair.candidate??'—'}} {{pair.candidate?pair.unit:''}}</span>
          <span>{{pair.status==='PASSED'?'单条一致':verdictLabel[pair.status]}}</span>
        </template>
      </div>
    </template>
  </section>
</template>
<style scoped>
.node-proof{margin-top:12px;border-left:3px solid var(--cyan);padding:12px 16px;background:var(--raised)}
.reading{color:var(--cyan);font-size:1.25rem}
.route{gap:4px 10px;margin-top:4px}
.route button{overflow-wrap:anywhere;white-space:normal}
.sampling{border-top:1px solid var(--line);padding-top:10px;margin-top:8px}
.values{display:grid;grid-template-columns:.6fr repeat(3,minmax(0,1fr));margin-top:8px;gap:8px;font-size:.9rem}
</style>
