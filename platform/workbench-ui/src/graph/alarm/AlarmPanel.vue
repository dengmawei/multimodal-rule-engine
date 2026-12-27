<script setup>
import {computed, ref, watch} from 'vue';
import AlarmTimeline from './AlarmTimeline.vue';
import PumpCounts from './PumpCounts.vue';
import {defaults, timeline, validStudy} from './study.js';

const props = defineProps({
  draft:Object, writable:Boolean,
  issues:/** @type {import('vue').PropType<ReturnType<typeof import('./change-chain.js').changeChainIssues>>} */(Array)
});
const emit = defineEmits(['apply','locate','repair']);
const counting = ref(false);
const saved = computed(() => props.draft.editor.alarmStudy);
const unsupported = computed(() => saved.value !== undefined && !validStudy(saved.value));
const form = ref({...defaults});
watch([saved, () => props.draft.revision, () => props.writable], () => {
  form.value = {...(unsupported.value ? defaults : saved.value ?? defaults)};
}, {immediate:true});
const valid = computed(() => validStudy(form.value));
const changed = computed(() => Object.keys(defaults).some(k => saved.value?.[k] !== form.value[k]));
const result = computed(() => valid.value ? timeline(form.value) : null);
</script>

<template>
  <section class="alarm-study" aria-label="告警与事件统计样本">
    <div v-for="issue in issues" :key="issue.edge.edgeId" class="notice">
      <p>画布连线 {{issue.edge.edgeId}} 的 {{issue.edge.from.portId}} 分支只保留部分判断。持续告警需要完整的降温、失效和同值更新。改接会修改当前规则，可撤销。</p>
      <button class="text-button" @click="emit('locate',issue.target)">定位 {{issue.target.nodeId}}</button>
      <button v-if="issue.edges" class="secondary" :disabled="!writable" @click="emit('repair',draft,issue)">
        改接 {{issue.from.nodeId}}.out → {{issue.target.nodeId}}.{{issue.edge.to.portId}} 并预览
      </button>
      <span v-else>请核对判断主路、包版本和端口要求，重新预览兼容性。</span>
    </div>
    <p v-if="unsupported" class="notice">无法识别本修订的告警样本配置，已保留原文。</p>
    <template v-else>
      <div class="toolbar">
        <div class="modes">
          <button :aria-pressed="!counting" @click="counting=false">机组持续高温</button>
          <button :aria-pressed="counting" @click="counting=true">泵事件跨小时统计</button>
        </div>
        <span>固定样本 · {{writable?'仅随草稿保存，不参与运行':'当前只读'}}</span>
      </div>
      <div class="study-body">
        <fieldset :disabled="!writable">
          <template v-if="!counting">
            <legend>U01 实时均温 · 全员有效</legend>
            <p>上游触发条件为均温 &gt; 85 ℃</p>
            <label>触发持续秒数<input type="number" min="0" step="1" required v-model.number="form.triggerSeconds"></label>
            <label>自动恢复<select v-model="form.recovery">
              <option value="independent">独立条件 · 均温 ≤ 80 ℃</option>
              <option value="false">触发明确不成立 · ≤ 85 ℃</option>
            </select></label>
            <label>恢复持续秒数<input type="number" min="0" step="1" required v-model.number="form.recoverySeconds"></label>
            <p>0 秒立即生效。未知中断计时，已开启告警保留。</p>
          </template>
          <template v-else>
            <legend>按泵独立告警 · 归属机组 U01</legend>
            <label>样本范围<select v-model="form.scope">
              <option value="U01">U01 全部泵</option><option>D1</option><option>D2</option>
            </select></label>
            <label>事件标识唯一范围<select v-model="form.identity">
              <option value="source">来源 + eventId</option>
              <option value="device">来源 + 设备 + eventId</option>
            </select></label>
            <label>触发对象去重<select v-model="form.distinct">
              <option value="device">设备 ID</option><option value="group">所属机组 ID</option>
            </select></label>
            <p>告警编号只用于配对。触发与恢复各有独立事件编号。</p>
          </template>
          <button v-if="writable" class="primary" :disabled="!valid||!changed"
            @click="emit('apply',draft,{...form})">{{changed?'将样本配置写入草稿':'与当前草稿一致'}}</button>
        </fieldset>
        <div class="reading">
          <p v-if="!valid" role="alert" class="error">请在机组持续高温中填写非负整数秒，换算成毫秒后须为安全整数。</p>
          <PumpCounts v-else-if="counting" :settings="form"/>
          <AlarmTimeline v-else :result="result" :independent="form.recovery==='independent'"/>
          <p class="delivery">目标回执 · 样本未外发。HTTP 与 Kafka 分别查证，回执未知不改变告警状态或事件次数。</p>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.alarm-study{padding:12px 16px;background:var(--surface);font-size:13px;font-variant-numeric:tabular-nums}
.toolbar,.modes{display:flex;align-items:center;flex-wrap:wrap;gap:6px}
.toolbar{justify-content:space-between;gap:10px;margin-bottom:16px;color:var(--muted)}
.modes button{background:transparent;border:1px solid transparent}
.modes [aria-pressed=true]{color:var(--cyan);background:var(--tint);border-color:var(--cyan)}
.study-body{display:grid;grid-template-columns:245px minmax(0,1fr);gap:22px}
fieldset{padding-right:20px;border-right:1px solid var(--line)}
legend{font-weight:600;padding:0;margin-bottom:8px}
input,select{width:100%;margin-bottom:10px}
p{color:var(--muted)}
.delivery{border-top:1px solid var(--line);padding-top:10px;margin:12px 0 0}
.reading{min-width:0}
.reading :deep(.plot){overflow:auto}
.reading :deep(table){border-collapse:collapse;white-space:nowrap;width:100%;margin:10px 0}
.reading :deep(:is(th,td)){padding:8px;text-align:left;border-bottom:1px solid var(--line)}
.reading :deep(th){color:var(--muted);font-weight:500}
@media(max-width:900px){
  .study-body{grid-template-columns:minmax(0,1fr)}
  fieldset{padding:0;border:0}
}
</style>
