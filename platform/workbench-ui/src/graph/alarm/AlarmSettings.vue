<script setup>
import {computed,ref,watch} from 'vue';
import {alarmChanges,alarmConfig,alarmFields,fieldError} from './scenario.js';
import {defaults,timeline} from './study.js';

defineOptions({inheritAttrs:false});
const props=defineProps({
  graph:Object,scope:Object,analysis:Object,scenario:Object,applyBatch:Function,locate:Function,
  writable:Boolean,ready:Boolean,repair:Object,restoreEdge:Function
});
// 插槽实例可能复用。每次画布提交、撤销或重新载入均以节点原文刷新表单基准。
const model=computed(()=>alarmConfig(props.graph));
const form=ref(null);
watch(model,value=>{form.value=value ? alarmFields(value) : null;},{immediate:true});
const error=computed(()=>model.value && fieldError(model.value,form.value));
const editable=computed(()=>props.ready && props.writable && props.scenario?.kind==='ALARM'
  && props.scenario.editSequence===props.scope.editSequence);
const changed=computed(()=>model.value && (!model.value.linked || Object.entries(alarmFields(model.value))
  .some(([k,v])=>form.value[k]!==v)));
const sample=computed(()=>{
  if(!model.value || model.value.high!==85 || model.value.low!==80 || error.value)return null;
  const {triggerSeconds,recoverySeconds,recovery}=form.value;
  return timeline({...defaults,triggerSeconds,recoverySeconds,recovery:recovery?'independent':'false'});
});
const issues=computed(()=>props.analysis?.diagnostics.filter(d=>d.severity==='ERROR' && model.value?.nodes[d.nodeId])??[]);
function apply(){
  if(editable.value && changed.value && !error.value && !props.repair)
    props.applyBatch(alarmChanges(model.value,form.value));
}
</script>

<template>
  <section class="settings" aria-label="持续告警与事件计数">
    <h3>{{scope.selection.groupId}} 持续告警</h3>
    <button v-for="(issue,index) in issues" :key="index" class="text-button"
      @click="locate({...model.nodes[issue.nodeId],focusPort:issue.portId})">
      定位 {{issue.nodeId}} {{issue.fieldPath}} · {{issue.code}}
    </button>
    <div v-if="repair" class="notice">
      <p>判断须保留同值、降温、缺测和失效。事件须经独立映射后计数。</p>
      <button :disabled="!editable" @click="restoreEdge(repair)">
        恢复 {{repair.from.nodeId}}.out → {{repair.to.nodeId}}.in
      </button>
    </div>
    <p v-if="!model">请核对四个原包节点及具名温度判断，其他配置请使用原包编辑。</p>
    <template v-else>
      <p>上游 hot &gt; {{model.high}} ℃，cool ≤ {{model.low}} ℃。要求全员，未知只取消计时，保持当前开关。</p>
      <fieldset :disabled="!editable || !!repair">
        <label>触发持续时间（秒）<input type="number" min="0" step="1" v-model.number="form.triggerSeconds"></label>
        <label>恢复依据<select v-model="form.recovery">
          <option value="cool">独立判断 cool</option>
          <option value="">hot 明确为假</option>
        </select></label>
        <label>恢复持续时间（秒）<input type="number" min="0" step="1" v-model.number="form.recoverySeconds"></label>
        <small>0 秒立即生效。修改计时或恢复依据时请同步换版。</small>
        <label>告警定义版本<input v-model="form.definitionVersion" maxlength="128"></label>
        <p v-if="sample">固定缺测样本推演 · {{sample.events.map(e=>(e.transition==='TRIGGERED'?'触发 ':'恢复 ')+e.at+' 秒').join('，') || '220 秒内无事件'}}</p>
        <h3>事件映射与去重</h3>
        <p>来自 sustained-alarm.out · {{model.alarm.definitionId}} · 规则 {{model.alarm.ruleVersion}}</p>
        <p v-if="!model.linked" class="notice">映射与告警不一致，应用时将同步来源、定义、版本与策略。</p>
        <p>{{model.count.branch}} 按生效时间分窗，等待可信进度。以生产者、运行范围、事件号精确去重。实例号只配对，目标回执不计次。</p>
        <div v-for="item in model.count.items" :key="item.field" class="item">
          <strong>{{item.field}}</strong>
          <label v-if="item.method==='DISTINCT' && form.actions">对象去重范围
            <select v-model="form.actions">
              <option value="TRIGGERED">触发</option><option value="RECOVERED">恢复</option>
              <option value="TRIGGERED,RECOVERED">触发或恢复</option>
            </select>
          </label>
          <span v-else>{{item.actions.map(a=>a==='TRIGGERED'?'触发':a==='RECOVERED'?'恢复':a).join('、')}} · {{item.method==='DISTINCT'?'不同对象数':'次数'}}</span>
        </div>
        <p class="notice">机组告警没有泵级 objectId。命中对象统计时为 MISSING_OBJECT，不能按零台或成员数展示。</p>
        <label>窗尾去重保留（毫秒）<input type="number" min="1" v-model.number="form.retentionMillis"></label>
        <label>每组事件上限<input type="number" min="1" max="64" v-model.number="form.maxEvents"></label>
        <label>每项对象上限<input type="number" min="1" max="64" v-model.number="form.maxObjects"></label>
        <p v-if="error" role="alert">{{error}}</p>
        <button class="primary" :disabled="!!error||!changed" @click="apply">应用告警与计数并预检</button>
      </fieldset>
      <p>完整计数链暂不支持隔离试算。预检通过后仍不可运行。</p>
    </template>
  </section>
</template>

<style scoped>
.settings{margin:14px 0;padding-top:12px;border-top:1px solid var(--line);font-size:13px;overflow-wrap:anywhere}
.settings p,small{display:block;margin:8px 0;color:var(--muted)}
.settings input,.settings select{width:100%;margin-bottom:8px}
.item{display:flex;justify-content:space-between;gap:6px;padding:5px 0;border-bottom:1px solid var(--line)}
.settings [role=alert]{color:var(--red)}
.settings button{white-space:normal;overflow-wrap:anywhere}
</style>
