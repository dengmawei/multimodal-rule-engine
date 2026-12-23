<script setup>
import {computed, ref} from 'vue';
import {fieldName} from './stream.js';

/** @typedef {ReturnType<typeof import('./sample.js').inspectSample>} Sample */
const props = defineProps({samples: {type: /** @type {import('vue').PropType<Sample[]>} */ (Array), required: true}});
const index = ref(Math.max(0, props.samples.findIndex(row => row.error)));
const sample = computed(() => props.samples[index.value]);
</script>

<template>
  <section class="intake-panel" aria-label="报文解析">
    <div class="section-heading">
      <h2>报文解析</h2>
      <label class="actions">样本
        <select v-model="index" aria-label="选择报文">
          <option v-for="(row, i) of samples" :key="i" :value="i">
            {{ row.deviceId || '未知设备' }} · 分区 {{ row.partition }} · 位置 {{ row.position }}{{ row.error ? ' · 异常' : '' }}
          </option>
        </select>
      </label>
    </div>
    <p v-if="sample.error" role="alert" class="error">
      分区 {{ sample.partition }} · 位置 {{ sample.position }} · {{ sample.error }}。请核对原值与字段声明，重新采样。
    </p>
    <div class="decode">
      <div>
        <h3>原报文</h3>
        <pre v-if="sample.rawJson">{{ sample.rawJson }}</pre>
        <p v-else class="muted">含未声明或无法核对的字段，原文已隐藏。</p>
      </div>
      <div v-if="sample.values">
        <h3>字段核对</h3>
        <table>
          <thead><tr><th>字段路径</th><th>原值</th><th>类型</th><th>单位</th></tr></thead>
          <tbody>
            <tr><th>deviceId</th><td>{{ sample.deviceId || '无效' }}</td><td>STRING</td><td>—</td></tr>
            <tr><th>timestamp</th><td>{{ sample.timestamp || '无效' }}</td><td>INT64</td><td>ms</td></tr>
            <tr v-for="field of sample.values" :key="field.fieldPath" :class="{danger: field.invalid}">
              <th>{{ field.path || field.fieldPath }} <small>{{ fieldName(field.fieldPath) }}</small></th>
              <td>{{ field.literal }}<strong v-if="field.invalid"> 类型不符</strong></td>
              <td>{{ field.type }}</td><td>{{ field.unit }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </section>
</template>

<style scoped>
.decode{display:grid;grid-template-columns:minmax(0,2fr) minmax(0,3fr);gap:24px}
h3{font-size:14px;color:var(--muted);font-weight:500}
pre{margin:0;line-height:1.9;border-radius:5px;min-height:118px}
table{width:100%;border-spacing:0;table-layout:fixed;text-align:left}
td,th{padding:6px 4px;border-bottom:1px solid var(--line);font-weight:400}
thead{color:var(--muted);font-size:12px}
tbody{font:14px/1.5 Consolas,monospace}
small{font-family:"Microsoft YaHei UI",sans-serif}
th:first-child{width:35%}
th:nth-child(2){width:33%}
th:last-child{width:12%}
td:nth-child(2){color:var(--cyan);font-weight:600}
.danger td:nth-child(2){color:inherit}
@media(max-width:970px){.decode{grid-template-columns:minmax(0,1fr);gap:16px}pre{min-height:0}}
@media(max-width:540px){
  tbody{font-size:12px}
  th:first-child{width:30%}
  th:nth-child(2){width:34%}
  td,th{padding:6px 2px}
  small{display:block}
}
</style>
