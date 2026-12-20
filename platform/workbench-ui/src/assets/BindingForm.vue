<script setup>
import {computed, ref, shallowRef, watch, onBeforeUnmount} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import {AcquisitionApi} from '../api/acquisition-api.js';
import ObjectList from '../shared/ObjectList.vue';
import {fieldName, validId} from '../acquisition/stream.js';
import {mismatch, bindingMatches} from './model.js';

const props = defineProps({asset:Object, point:Object, source:Object, preset:Object, busy:Boolean});
const emit = defineEmits(['submit','cancel','denied']);
const {client, space} = useWorkspace();
const api = new AcquisitionApi(client,space);
const initial = props.source ?? props.point.binding?.stream;
const query = ref({streamId:initial?.streamId ?? '',streamRevision:initial?.streamRevision ?? '',
  parserRevision:initial?.parserRevision ?? ''});
const rows = shallowRef([]), stream = shallowRef(null), cursor = ref(null), chosen = shallowRef(props.preset);
const error = ref(''), reading = ref(false), confirmed = ref(false);
const items = computed(() => rows.value.map(row => ({
  id:row.acquisitionPointId,revision:stream.value.streamRevision,label:row.deviceId,
  detail:row.fieldPath + ' · ' + row.type + ' ' + row.unit,data:row
})));
const reason = computed(() => mismatch(props.point,chosen.value));
const selection = computed(() => {
  if (reason.value) return null;
  const {acquisitionPointId,deviceId,fieldPath} = chosen.value;
  return {stream:stream.value,acquisitionPointId,deviceId,fieldPath};
});
const unchanged = computed(() => selection.value && bindingMatches(props.point.binding,selection.value));
let ticket = 0;
function reset() {
  ticket++;
  rows.value = [];
  stream.value = cursor.value = chosen.value = null;
  error.value = '';
  reading.value = confirmed.value = false;
}
watch(query, reset, {deep:true});
watch(chosen, () => { confirmed.value = false; });
onBeforeUnmount(() => ticket++);

async function lookup(more = false) {
  if (!more) reset();
  const read = ++ticket;
  reading.value = true;
  try {
    const expected = stream.value ?? props.source ?? {spaceId:space,...query.value};
    const page = await api.catalog(expected,cursor.value);
    if (read !== ticket) return;
    stream.value = page.ref;
    rows.value = [...rows.value,...page.rows];
    cursor.value = page.nextAfter;
    if (!rows.value.length) error.value = '此修订还没有登记采集点。';
  } catch (cause) {
    if (read !== ticket) return;
    reset();
    if ([401,403].includes(cause.status)) emit('denied',cause);
    else error.value = '无法读取采集点，请核对来源和修订。';
  } finally {
    if (read === ticket) reading.value = false;
  }
}
if (props.preset) stream.value = props.source;
else if (initial) void lookup();

function submit() {
  if (!selection.value || unchanged.value || !confirmed.value || reading.value || props.busy) return;
  emit('submit',{kind:'bindings',id:props.asset.assetId,expectedRevision:props.asset.revision,
    body:{businessPointId:props.point.businessPointId,...selection.value}});
}
</script>

<template>
  <h2>绑定测点</h2>
  <p><strong>{{asset.assetId}} / {{point.name}}</strong>　{{point.pointCode}} · {{point.type}} {{point.unit}}</p>
  <p v-if="point.binding" class="notice">当前绑定 {{point.binding.deviceId}} / {{point.binding.acquisitionPointId}}，确认后将替换。</p>
  <fieldset :disabled="busy || reading">
    <form v-if="!source" class="lookup" @submit.prevent="lookup()">
      <label>流 ID<input v-model.trim="query.streamId" required></label>
      <label>流修订<input v-model="query.streamRevision" inputmode="numeric" required></label>
      <label>解析修订<input v-model="query.parserRevision" inputmode="numeric" required></label>
      <button :disabled="!validId(query.streamId)">查询</button>
    </form>
    <p v-if="stream" class="muted">来源 {{stream.sourceInstanceId}} · {{stream.streamId}} · 流 {{stream.streamRevision}} / 解析 {{stream.parserRevision}}</p>
    <ObjectList v-if="rows.length" label="筛选采集点" :scope="JSON.stringify(stream)" :items="items"
      @select="chosen=$event.data" placeholder="查找设备、字段或采集点"/>
    <button v-if="cursor" class="text-button" @click="lookup(true)">加载更多设备</button>
    <p v-if="reading" role="status">正在核对采集点…</p>
    <p v-if="error" role="alert" class="error">{{error}}</p>
    <div v-if="chosen" class="mapping">
      <strong>{{chosen.deviceId}} · {{fieldName(chosen.fieldPath)}} <code>{{chosen.fieldPath}}</code></strong>
      <div>{{chosen.acquisitionPointId}} → {{point.businessPointId}} · {{asset.assetId}}</div>
      <p v-if="reason" class="error" role="alert">{{reason}}</p>
      <p v-else-if="unchanged">当前已绑定此采集点。</p>
      <label v-else class="field-check"><input type="checkbox" v-model="confirmed">确认此设备字段用于 {{asset.assetId}} 的{{point.name}}</label>
    </div>
  </fieldset>
  <div class="actions">
    <button :disabled="busy" @click="emit('cancel')">取消</button>
    <button class="primary" :disabled="busy || reading || !confirmed || !selection || unchanged" @click="submit">确认绑定</button>
  </div>
</template>

<style scoped>
.lookup{display:grid;gap:10px;grid-template-columns:2fr 1fr 1fr auto;align-items:end;margin-bottom:10px}
.lookup label{display:grid;grid-template-columns:minmax(0,1fr);gap:4px;min-width:0;padding:0}
.lookup input{width:100%;min-width:0}
.mapping{background:var(--tint);border-left:3px solid var(--cyan);padding:12px;line-height:1.9;margin-top:12px}
.mapping .field-check{display:flex;align-items:center;margin-top:6px}
.mapping input{flex:none}
.mapping p{margin:6px 0 0}
.actions{position:sticky;bottom:-1px;background:var(--surface);padding:10px 0;margin-top:6px}
:deep(.object-results){max-height:min(24dvh,185px)}
@media(max-width:560px){.lookup{grid-template-columns:1fr 1fr}.lookup label:first-child{grid-column:1/-1}}
</style>
