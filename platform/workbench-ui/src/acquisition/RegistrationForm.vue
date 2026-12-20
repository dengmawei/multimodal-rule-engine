<script setup>
import {computed, ref, watch} from 'vue';
import {batchError, fieldName} from './stream.js';

/** @typedef {ReturnType<typeof import('./stream.js').registrationRows>} Devices */
const props = defineProps({
  devices: {type: /** @type {import('vue').PropType<Devices>} */ (Array), required: true},
  busy: Boolean,
  frozen: Boolean,
  readOnly: Boolean
});
const emit = defineEmits(['submit', 'edit']);
const confirming = ref(false);
const selected = computed(() => props.devices.filter(device => device.selected));
const count = computed(() => selected.value.reduce((total, device) => total + device.points.length, 0));
const error = computed(() => batchError(selected.value));
watch(() => props.devices, () => { confirming.value = false; }, {deep:true});

function submit() {
  if (props.readOnly || props.frozen || props.busy || error.value) return;
  if (!confirming.value) {
    confirming.value = true;
    return;
  }
  confirming.value = false;
  emit('submit', selected.value);
}
</script>

<template>
  <form class="intake-panel" aria-label="批量登记" @submit.prevent="submit" @input="emit('edit')">
    <div class="section-heading">
      <h2>登记采集点</h2>
      <span class="muted">已选 {{ selected.length }} 台设备 · {{ count }} 个单值点</span>
    </div>
    <fieldset :disabled="busy || readOnly || frozen">
      <div v-for="device in devices" :key="device.deviceId" class="device-row">
        <label class="field-check">
          <input v-model="device.selected" type="checkbox" :aria-label="'选择设备 ' + device.deviceId">
          <strong>{{ device.deviceId }}</strong>
        </label>
        <div class="point-ids">
          <label v-for="point of device.points" :key="point.fieldPath">
            <span>{{ fieldName(point.fieldPath) }} <code>{{ point.fieldPath }}</code></span>
            <input v-model.trim="point.acquisitionPointId" :disabled="!device.selected" maxlength="128"
              :aria-label="device.deviceId + ' ' + point.fieldPath + ' 采集点 ID'"
              autocomplete="off" spellcheck="false" placeholder="采集点 ID">
          </label>
        </div>
      </div>
      <div class="section-heading submit-row">
        <span v-if="readOnly" class="read-only">当前只读</span>
        <span v-else-if="frozen" class="muted">正在核对原批次，暂时无法编辑。</span>
        <span v-else-if="error" class="muted">{{ error }}</span>
        <span v-else-if="confirming" role="status">确认登记 {{ selected.length }} 台设备的 {{ count }} 个采集点？点号冲突时整批不写入。</span>
        <span v-else class="muted">仅登记采集设备和采集点，重复登记相同内容不会新增点。</span>
        <div class="actions">
          <button v-if="confirming" type="button" @click="confirming=false">取消</button>
          <button class="primary" type="submit" :disabled="!!error || readOnly || busy || frozen">
            {{ busy ? '登记中…' : confirming ? '确认登记' : '批量登记' }}
          </button>
        </div>
      </div>
    </fieldset>
  </form>
</template>

<style scoped>
.device-row,.point-ids,.point-ids label{display:grid;align-items:center;gap:12px;min-width:0}
.device-row{grid-template-columns:minmax(90px,16%) minmax(0,1fr);padding:12px 0;border-top:1px solid var(--line)}
.field-check{color:var(--ink);font-size:15px}
.point-ids{grid-template-columns:repeat(auto-fit,minmax(min(100%,350px),1fr));gap:10px 24px}
.point-ids label{grid-template-columns:minmax(0,1fr) minmax(110px,48%)}
.point-ids code{color:var(--muted);font-size:13px}
.point-ids input{width:100%;min-width:0}
.submit-row{margin:4px 0 0;padding-top:14px;border-top:1px solid var(--line)}
@media(max-width:650px){
  .device-row{grid-template-columns:minmax(0,1fr)}
  .point-ids code{display:block}
  .submit-row button{min-height:44px}
}
</style>
