<script setup>
import {computed, onBeforeUnmount, ref, shallowRef} from 'vue';
import {AcquisitionApi} from '../api/acquisition-api.js';
import {useWorkspace} from '../shell/workspace.js';
import {readFailure} from '../shared/interaction.js';
import {readBindings} from './binding-workbook.js';
import {preflight,reconcile} from './binding-list.js';

const props = defineProps({assets:Object,data:Object,busy:Boolean,progress:String});
const emit = defineEmits(['cancel','submit','denied']);
const {client,space,signal} = useWorkspace();
const api = new AcquisitionApi(client,space);
const items = shallowRef([]), lines = ref([]), error = ref(''), reading = ref(false);
const selected = computed(() => items.value.filter(item => lines.value.includes(item.line) && !item.reason));
let live = true;
onBeforeUnmount(() => { live = false; });

async function inspect(event) {
  const file = event.target.files[0];
  items.value = lines.value = [];
  error.value = '';
  if (!file) return;
  reading.value = true;
  let parsed = false;
  try {
    const rows = await readBindings(file);
    parsed = true;
    const active = () => live && !signal.aborted;
    if (!active()) return;
    const local = await preflight(props.data,rows,api,active);
    if (!active()) return;
    items.value = props.data.versions ? reconcile(local,await props.assets.preflight(rows)) : local;
  } catch (cause) {
    if (!live) return;
    if (readFailure(cause) === 'DENIED') emit('denied',cause);
    else error.value = cause.message === 'EXTERNAL_CATALOG' ?
      '这是外部目录 Excel，请先转换为 JSONL，再到数据接入的「目录同步」导入。' :
      parsed ? '预检未完成，请核对空间、来源、标识和目录修订后重新选择文件。' :
        '请使用业务绑定模板，保留 bindings 单表、原列序和连续文本行，不能包含公式。';
    event.target.value = '';
  } finally {
    reading.value = false;
  }
}
</script>

<template>
  <h2>业务绑定 Excel</h2>
  <p>仅为已登记的采集点配对。外部目录 Excel 用于一级映射，请在采集目录处理。</p>
  <a href="./business-bindings.xlsx" download>下载业务绑定模板</a>
  <span class="muted">　全部列填文本，最多 500 行、1 MB</span>
  <input type="file" aria-label="选择业务绑定 Excel" accept=".xlsx" :disabled="reading || busy" @change="inspect">
  <p v-if="error" role="alert" class="error">{{error}}</p>
  <p v-if="reading" role="status">正在核对来源及采集点…</p>
  <template v-if="items.length">
    <div class="preview">
      <label v-for="item in items" :key="item.line" :class="{picked:lines.includes(item.line)}">
        <input type="checkbox" v-model="lines" :value="item.line" :disabled="!!item.reason || busy"
          :aria-label="'选择第 '+item.line+' 行'">
        <span>第 {{item.line}} 行 · {{item.row.deviceId}} / {{item.body.fieldPath ?? item.row.pointCode}}
          <small>{{item.row.acquisitionPointId}} · {{item.row.sourceInstanceId}}</small>
          <small>{{item.row.streamId}} · 流 {{item.row.streamRevision}} / 解析 {{item.row.parserRevision}}</small>
        </span>
        <span>{{item.row.assetId}} · {{item.row.businessPointId}}
          <small>实例修订 {{item.row.assetRevision}}</small>
          <small v-if="item.before">原 {{item.before.stream.sourceInstanceId}} / {{item.before.acquisitionPointId}} · 绑定 {{item.before.bindingRevision}}</small>
          <small v-else-if="!item.reason">原未绑定</small>
        </span>
        <strong :class="{danger:item.reason && item.reason!=='无变化'}">{{item.action}}</strong>
      </label>
    </div>
    <p>已选 {{selected.length}} / {{items.length}} 项。逐行提交，遇错停止，已写入的行会保留。</p>
  </template>
  <p v-if="busy" role="status">{{progress}}</p>
  <div class="actions">
    <button :disabled="busy" @click="emit('cancel')">取消</button>
    <button class="primary" :disabled="!selected.length || busy || reading" @click="emit('submit',selected)">确认绑定所选项</button>
  </div>
</template>

<style scoped>
.preview{max-height:43dvh;overflow:auto;margin-bottom:12px}
label{display:grid;grid-template-columns:auto 1.2fr 1fr minmax(70px,14%);align-items:center;gap:12px;padding:10px;border-bottom:1px solid var(--line)}
.picked{background:var(--tint)}
small{display:block}
@media(max-width:660px){label{grid-template-columns:auto 1fr}span,strong{grid-column:2}}
</style>
