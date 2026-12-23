<script setup>
import {computed} from 'vue';
import {pointFields, position, streamRef} from './stream.js';

const props = defineProps({settings: {type:Object, required:true}, origin: Object, busy:Boolean});
const emit = defineEmits(['sample']);
const layout = computed(() => props.settings.stream.layout);
const error = computed(() => {
  const {stream, start, limit} = props.settings;
  try {
    streamRef(stream.ref, stream.ref.spaceId);
  } catch { return '请填写流 ID 和非负整数修订号。'; }
  try {
    pointFields(stream.fields);
  } catch { return '请核对字段路径、点码和单位，路径与点码各自不能重复。'; }
  try {
    position(start);
  } catch { return '起始位置须为非负的 64 位整数。'; }
  return Number.isInteger(limit) && limit >= 1 && limit <= 32 ? '' : '采样条数须在 1 到 32 之间。';
});
function addField() {
  props.settings.stream.fields.push({
    fieldPath:'properties.', pointCode:'', type:{kind:'primitive', data:'FLOAT64'}, unit:''
  });
}
</script>

<template>
  <form aria-label="流与字段声明" @submit.prevent="!error && emit('sample')">
    <div class="stream-options">
      <label>流 ID<input v-model="settings.stream.ref.streamId" maxlength="128" required></label>
      <label>流修订<input v-model="settings.stream.ref.streamRevision" inputmode="numeric" maxlength="128" required></label>
      <label>解析修订<input v-model="settings.stream.ref.parserRevision" inputmode="numeric" maxlength="128" required></label>
      <label>分区<select v-model="settings.partition" aria-label="分区">
        <option v-for="id in origin.partitions" :key="id" :value="id">{{ id }}</option>
      </select></label>
      <label>起始位置<input v-model="settings.start" inputmode="numeric" maxlength="19" required></label>
      <label>采样条数<input v-model.number="settings.limit" type="number" min="1" max="32" required></label>
    </div>
    <p v-if="layout" class="muted">
      v2 {{ layout.pointCodePointer ? '单点' : '多点' }} · 设备 {{ layout.devicePointer }} · 毫秒时间 {{ layout.timestampPointer }}
      <span v-if="layout.pointCodePointer"> · 点码 {{ layout.pointCodePointer }}</span>
      <span v-for="field in settings.stream.fields" :key="field.pointCode">
        · {{ field.pointCode }} 取自 {{ layout.valuePointers[field.pointCode] }}（{{ field.unit }}）
      </span>
    </p>
    <details v-else :open="!!error || undefined">
      <summary>字段声明（{{ settings.stream.fields.length }}）</summary>
      <p class="muted">deviceId 与 timestamp 为必需字段。变更点码、类型或单位时，请使用新修订。</p>
      <div v-for="(field,i) of settings.stream.fields" :key="i" class="field-options">
        <label>字段路径<input v-model="field.fieldPath" required maxlength="139"></label>
        <label>点码<input v-model="field.pointCode" required maxlength="128"></label>
        <label>类型<select v-model="field.type.data">
          <option v-for="type in ['FLOAT64','INT32','INT64','BOOLEAN','STRING']" :key="type">{{ type }}</option>
        </select></label>
        <label>单位<input v-model="field.unit" required maxlength="1024"></label>
        <button type="button" class="text-button" :aria-label="'移除字段 ' + (Number(i)+1)"
          :disabled="settings.stream.fields.length === 1" @click="settings.stream.fields.splice(i,1)">移除</button>
      </div>
      <button type="button" class="text-button" :disabled="settings.stream.fields.length >= 32" @click="addField">添加字段</button>
    </details>
    <div class="section-heading">
      <span v-if="error" role="alert" class="danger">{{ error }}</span>
      <span v-else-if="layout" class="muted">仅采样核对。可在 JSON 试解析中切换布局，刷新来源恢复默认声明。</span>
      <span v-else class="muted">按声明解析单值点，无需上报质量码。</span>
      <button type="submit" class="primary" :disabled="!!error || busy">{{ busy ? '采样中…' : '采样预览' }}</button>
    </div>
  </form>
</template>

<style scoped>
.stream-options,.field-options{display:grid;gap:12px;align-items:end}
.stream-options{grid-template-columns:2fr 1fr 1fr 1fr 1.5fr 1fr}
.field-options{grid-template-columns:2fr 1fr 1fr 1fr auto;margin-bottom:12px}
.field-options button{align-self:end;min-height:40px}
.section-heading{margin:0}
@media(max-width:840px){
  .stream-options{grid-template-columns:repeat(3,minmax(0,1fr))}
  .field-options{grid-template-columns:repeat(2,minmax(0,1fr));border-bottom:1px solid var(--line)}
  .field-options button{justify-self:start}
}
@media(max-width:540px){
  .stream-options{grid-template-columns:repeat(2,minmax(0,1fr))}
}
</style>
