<script setup>
import {computed, ref, shallowRef} from 'vue';
import {examples, trial} from './pressure.js';

const emit = defineEmits(['apply']);
defineProps({canApply:Boolean});
const mode = ref('local');
const example = computed(() => examples[mode.value]);
const json = ref(example.value.json);
const last = shallowRef(null);
const error = ref('');
const changed = ref(false);

function parse() {
  const result = trial(mode.value, json.value);
  changed.value = false;
  error.value = result.error;
  if (!result.error) last.value = result;
}
function select(key) {
  mode.value = key;
  json.value = example.value.json;
  last.value = null;
  parse();
}
parse();
</script>

<template>
  <section class="intake-panel" aria-label="JSON 试解析">
    <div class="section-heading">
      <h2>JSON 试解析</h2>
      <div class="actions">
        <button v-for="(item,key) in examples" :key="key" :aria-pressed="mode===key"
          @click="select(key)">{{ item.name }}</button>
      </div>
    </div>
    <p class="muted">本地样本仅用于核对字段。编辑内容不会上传、登记或进入实时计算。</p>
    <div class="trial">
      <div>
        <label>样本 JSON
          <textarea v-model="json" maxlength="65536" spellcheck="false" @input="changed=true; error=''"/>
        </label>
        <div class="actions">
          <button class="primary" @click="parse">试解析</button>
          <button class="text-button" @click="select(mode)">还原样本</button>
        </div>
        <p v-if="error" role="alert" class="error">试解析失败 · {{ error }}。请修正后重试。</p>
      </div>
      <div aria-live="polite" class="result">
        <strong>{{ error || changed ? '上次成功记录' : '试解析成功' }}</strong>
        <span v-if="error" class="muted"> · 已过期，仅供核对</span>
        <span v-if="changed" class="muted"> · 当前输入待解析</span>
        <p>plant-a / <code>{{ example.instance }}</code></p>
        <p class="muted">pump-pressure · 流修订 1 · 解析修订 {{ example.parserRevision }}</p>
        <template v-if="last">
          <p>设备 {{ last.deviceId }} · 时间戳 {{ last.timestamp }} ms</p>
          <div class="reading" v-for="value in last.values" :key="value.pointCode">
            <div>{{ value.pointCode==='inlet' ? '入口压力' : '出口压力' }}
              <code>{{ value.path || value.fieldPath }}</code>
            </div>
            <b>{{ value.literal }} <small>{{ value.unit }}</small></b>
          </div>
        </template>
      </div>
    </div>
    <button v-if="canApply" class="text-button" :disabled="changed || !!error"
      @click="emit('apply', mode)">将字段和修订套用到当前 Kafka 来源</button>
  </section>
</template>

<style scoped>
[aria-pressed=true]{background:var(--tint);color:var(--cyan);border-color:var(--cyan)}
.trial{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:var(--gap)}
textarea{width:100%;min-height:140px;padding:12px;resize:vertical;font:15px/1.7 Consolas,monospace}
.actions{margin-top:8px}
.result{padding-left:var(--gap);border-left:3px solid var(--cyan)}
.result p{margin:6px 0}
.reading{display:flex;align-items:center;justify-content:space-between;gap:8px;border-top:1px solid var(--line);padding:8px 0}
.reading code{display:block;color:var(--muted)}
b{color:var(--cyan);font:600 22px Consolas,monospace}
small{font-size:13px}
@media(max-width:850px){.trial{grid-template-columns:minmax(0,1fr)}}
</style>
