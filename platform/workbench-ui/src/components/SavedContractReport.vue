<script setup>
import {onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {LatestRead} from '../catalog/latest-read.js';
import {GraphApi} from '../api/graph-api.js';

const props = defineProps({
  client: {type: Object, required: true}, space: {type: String, required: true},
  graph: {type: String, required: true}, revision: {type: String, required: true},
});
const selected = ref(props.revision);
const emit = defineEmits(['debug-saved']);
const report = shallowRef(null);
const error = ref('');
const loading = ref(false);
const reads = new LatestRead();
const statusLabels = {VALID:'契约通过', PARTIAL:'待补充', INVALID:'需修复'};

// 查询中的旧修订即使稍晚返回，也不能改写新选择的报告或错误提示。
function reset() {
  reads.invalidate();
  report.value = null;
  error.value = '';
  loading.value = false;
}
watch(selected, reset, {flush:'sync'});
watch(() => [props.space, props.graph], () => {reset(); selected.value = props.revision;}, {flush:'sync'});
onBeforeUnmount(reset);

function query() {
  reset();
  loading.value = true;
  const api = new GraphApi(props.client, props.space);
  return reads.run(() => api.contractReport(props.graph, selected.value),
    value => {report.value = value; loading.value = false;},
    failure => {
      loading.value = false;
      if (failure.status === 404) error.value = '未找到该规则修订。';
      else if ([401,403].includes(failure.status)) error.value = '当前账户无法读取该规则。';
      else error.value = '无法读取契约报告，请核对修订号后重试。';
    });
}
</script>

<template>
  <section aria-label="已保存修订的契约报告">
    <h2>契约报告</h2>
    <form @submit.prevent="query">
      <label>报告修订号 <input v-model="selected" inputmode="numeric" maxlength="128"
        pattern="0|[1-9][0-9]*" required></label>
      <button class="secondary" :disabled="loading">{{ loading ? '读取中…' : '查看契约报告' }}</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="report">
      <p role="status">修订 {{ report.revision }} · {{ statusLabels[report.status] }} · 仅校验契约</p>
      <p class="mono">快照摘要 {{ report.snapshotDigest }}</p>
      <p v-if="report.planFingerprint" class="mono">冻结计划 {{ report.planFingerprint }}</p>
      <button v-if="report.planEvidence === 'FROZEN_PLAN'" class="secondary"
        @click="emit('debug-saved',report)">调试此修订</button>
      <button v-else-if="report.bindings.some(node => node.ports?.some(port => port.direction === 'INPUT')
        && node.ports?.some(port => port.direction === 'OUTPUT'))" class="secondary"
        @click="emit('debug-saved',report)">调试已保存节点</button>
      <p v-if="report.planEvidence === 'HISTORICAL_SUMMARY'">该修订仅保留历史分析摘要。</p>
      <ul v-if="report.bindings.length">
        <li v-for="node in report.bindings" :key="node.nodeId">{{ node.nodeId }} · {{ node.operatorType }} ·
          目录代次 {{ node.catalogGeneration }} <span class="mono">{{ node.packageDigest }}</span></li>
      </ul>
      <ul v-if="report.diagnostics.length">
        <li v-for="(issue, index) in report.diagnostics" :key="index">{{ issue.code }}
          {{ [issue.nodeId, issue.portId, issue.edgeId, issue.fieldPath].filter(Boolean).join(' / ') }}</li>
      </ul>
    </template>
  </section>
</template>
