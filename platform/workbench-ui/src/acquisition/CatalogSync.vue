<script setup>
import {computed, ref, watch} from 'vue';
import {batchError} from './stream.js';

/** @typedef {Awaited<ReturnType<typeof import('./catalog-sync.js').registeredRows>>} LocalRows */
const props = defineProps({
  stream:Object, plan:Object, progress:String, lastVersion:String,
  local:{type: /** @type {import('vue').PropType<LocalRows>} */ (Array), required:true},
  busy:String, locked:Boolean, readOnly:Boolean
});
const emit = defineEmits(['load','submit','edit']);
const confirming = ref(false);
const fileInput = ref(null);
const rows = computed(() => props.plan?.rows ?? props.local.map(row => ({...row,point:row,state:'已登记'})));
const additions = computed(() => rows.value.filter(row => row.state === '待映射'));
const retained = computed(() => rows.value.filter(row => row.state === '本地保留').length);
const disabled = computed(() => !!props.busy || props.locked);
const issue = computed(() => {
  if (!props.plan) return '';
  if (props.plan.blocked) return props.plan.blocked;
  if (!additions.value.length) return '';
  const occupied = new Set(props.local.map(row => row.acquisitionPointId));
  if (additions.value.some(row => occupied.has(row.point.acquisitionPointId))) return '本地已占用该采集点 ID。';
  return batchError(props.plan.batch);
});
watch(() => props.plan, () => { confirming.value = false; });

function readFile(event) {
  const file = event.target.files[0];
  event.target.value = '';
  if (file) emit('load','file',file);
}
function submit() {
  if (!additions.value.length || props.readOnly || disabled.value || issue.value) return;
  if (!confirming.value) {
    confirming.value = true;
    return;
  }
  confirming.value = false;
  emit('submit',props.plan.batch);
}
</script>

<template>
  <section class="intake-panel" aria-label="目录同步与一级映射">
    <div class="section-heading">
      <h2>目录同步与一级映射</h2>
      <div class="actions">
        <button :disabled="disabled" @click="emit('load','local')">读取本地登记</button>
        <button :disabled="disabled" @click="emit('load','external')">同步外部目录</button>
        <button :disabled="disabled" @click="fileInput.click()">导入文件</button>
        <input ref="fileInput" type="file" aria-label="目录文件" accept=".csv,.jsonl" :disabled="disabled" @change="readFile">
      </div>
    </div>
    <div class="origin">
      <div>空间与来源实例 <code>{{ stream.ref.spaceId }} / {{ stream.ref.sourceInstanceId }}</code></div>
      <div>流 <strong>{{ stream.ref.streamId }}</strong>　流修订 {{ stream.ref.streamRevision }}　解析修订 {{ stream.ref.parserRevision }}</div>
    </div>
    <p class="muted">导入 UTF-8 CSV 或分页 JSONL（v1，最多 4 MiB）。仅按当前来源和声明匹配，缺项保留本地登记。</p>
    <div class="summary" aria-live="polite">
      <strong>本地已确认 {{ local.length }} 点</strong>
      <span v-if="lastVersion">本会话最近完整版本 {{ lastVersion }}</span>
      <span v-if="progress">{{ progress }}</span>
      <span v-if="busy==='catalog'">正在核对目录…</span>
      <template v-if="plan">
        <span>{{ plan.mode==='external' ? '外部目录' : '文件导入' }} · {{ plan.versionState }}</span>
        <b>待映射 {{ additions.length }} 点</b>
        <span>本地保留 {{ retained }} 点</span>
      </template>
    </div>
    <slot/>
    <p v-if="plan?.blocked" class="error" role="alert">{{ issue }} 整批未登记。</p>
    <form @submit.prevent="submit" @input="confirming=false; emit('edit')">
      <div v-if="rows.length" class="sheet">
        <div class="line columns" aria-hidden="true">
          <span>采集设备</span><span>点码与名称</span><span>字段路径</span><span>类型与单位</span><span>采集点 ID</span><span>核对结果</span>
        </div>
        <div v-for="row in rows" :key="JSON.stringify([row.deviceId,row.pointCode])" class="line">
          <div><strong>{{ row.deviceId }}</strong> <small>{{ row.deviceName }}</small></div>
          <div>{{ row.pointCode }} <small>{{ row.pointName }}</small></div>
          <code>{{ row.fieldPath }}</code>
          <span>{{ row.type }} · {{ row.unit }}</span>
          <input v-if="row.state==='待映射' && !plan.blocked" v-model.trim="row.point.acquisitionPointId"
            :aria-label="row.deviceId+' '+row.pointCode+' 采集点 ID'" placeholder="填写采集点 ID"
            autocomplete="off" maxlength="128" :disabled="disabled || readOnly">
          <code v-else>{{ row.point.acquisitionPointId || '—' }}</code>
          <strong class="state" :data-state="row.state">{{ row.state }}</strong>
        </div>
      </div>
      <p v-else-if="!busy" class="muted">当前没有可展示的点。可读取外部目录或导入文件。</p>
      <div v-if="additions.length && !plan.blocked" class="section-heading submit">
        <span v-if="readOnly">当前只读</span>
        <span v-else-if="locked">正在核对原批次，暂时无法编辑。</span>
        <span v-else-if="issue" class="muted">{{ issue }}</span>
        <span v-else-if="confirming">确认整批登记 {{ plan.batch.length }} 台设备的 {{ additions.length }} 个采集点？</span>
        <span v-else>仅新增采集点，已有映射保持不变。</span>
        <div class="actions">
          <button v-if="confirming" type="button" @click="confirming=false">取消</button>
          <button type="submit" class="primary" :disabled="!!issue || disabled || readOnly">
            {{ confirming ? '确认登记' : '核对一级映射' }}
          </button>
        </div>
      </div>
      <p v-else-if="plan && !plan.blocked" class="muted">没有待新增的采集点。</p>
    </form>
  </section>
</template>

<style scoped>
.actions input[type=file]{display:none}
.origin,.summary{display:flex;flex-wrap:wrap;align-items:center;gap:6px 24px;margin-bottom:12px;color:var(--muted)}
.origin code,.summary b{color:var(--cyan)}
.origin strong,.summary strong{color:var(--ink)}
.summary{padding:10px 14px;background:var(--tint);margin:0}
.sheet{max-height:55vh;overflow:auto;margin-bottom:12px}
.line{display:grid;align-items:center;grid-template-columns:1fr 1fr 1.25fr 1fr 1.4fr .65fr;gap:12px;
  padding:10px 14px;border-bottom:1px solid var(--line)}
.columns{position:sticky;top:0;background:var(--raised);color:var(--muted);font-size:13px}
small{display:block}
.state{color:var(--good)}
.state[data-state=待映射]{color:var(--amber)}
.state[data-state=字段冲突]{color:var(--red)}
.state[data-state=本地保留]{color:var(--muted)}
.submit{margin:0}
@media(max-width:850px){
  .line{grid-template-columns:repeat(2,minmax(0,1fr));gap:6px 12px;padding-inline:4px}
  .columns{display:none}
  .line input{grid-column:1/-1}
  .state{grid-column:2;grid-row:1;text-align:right}
  small{display:inline}
  .sheet{max-height:none}
  button{min-height:44px}
}
</style>
