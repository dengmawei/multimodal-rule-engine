<script setup>
import {computed,reactive,ref} from 'vue';
import {buildFixture,debugKinds,sourceStep} from '../graph/debug-fixture.js';
import NodeSampleBoundary from './NodeSampleBoundary.vue';

const props = defineProps({binding:{type:Object,required:true},client:{type:Object,required:true},
  space:{type:String,required:true},busy:Boolean});
const emit = defineEmits(['submit']);
const fields = reactive({partitions:'',start:'',end:'',clock:'',limit:'20'});
const operators = computed(()=>props.binding.bindings.filter(item=>item.ports?.some(port=>port.direction==='INPUT')
  && item.ports?.some(port=>port.direction==='OUTPUT')));
const steps = ref([]), assertions = ref([]), kind = ref('DATA'), boundary = ref(null), error = ref('');
const node = ref(props.binding.planFingerprint ? '' : operators.value[0]?.nodeId || '');
let sequence = 0;
function addStep() {
  const key = ++sequence;
  steps.value.push({key,id:'step-'+key,kind:kind.value,partition:fields.partitions.trim().split(/[\s,，]+/)[0] || '',
    event:'',millis:'',afterData:'',mockArea:''});
}
function move(index, direction) {
  const row = steps.value.splice(index,1)[0];
  steps.value.splice(index+direction,0,row);
}
function submit() {
  error.value = '';
  try {
    const fixture = buildFixture(fields,steps.value,assertions.value);
    const nodeSample = node.value ? boundary.value.selection() : null;
    if (!nodeSample && !props.binding.planFingerprint) throw new Error('该修订仅能按已保存计算节点调试。');
    emit('submit',{graphId:props.binding.graphId,graphRevision:props.binding.revision,
      planFingerprint:props.binding.planFingerprint,selectedNodeId:node.value || null,...(nodeSample ? {nodeSample} : {}),fixture});
  } catch (failure) {error.value = failure.message;}
}
</script>

<template>
  <form class="debug-card" aria-label="调试输入" @submit.prevent="submit">
    <h2>固定输入</h2>
    <p class="muted">规则 {{ binding.graphId }} · 修订 {{ binding.revision }}。按清单顺序驱动隔离运行。</p>
    <fieldset :disabled="busy">
      <div class="debug-fields">
        <label>执行范围<select v-model="node"><option v-if="binding.planFingerprint" value="">完整规则图</option>
          <option v-for="item in operators" :key="item.nodeId" :value="item.nodeId">单节点 · {{ item.nodeId }}</option>
        </select></label>
        <label>来源分片（逗号分隔）<input v-model="fields.partitions" required placeholder="D1, D2"></label>
        <label>范围起点（毫秒）<input v-model="fields.start" required inputmode="numeric"></label>
        <label>范围终点（毫秒）<input v-model="fields.end" required inputmode="numeric"></label>
        <label>初始处理时间（可选，毫秒）<input v-model="fields.clock" inputmode="numeric"></label>
        <label>捕获明细上限<input v-model="fields.limit" required inputmode="numeric"></label>
      </div>
      <NodeSampleBoundary v-if="node" ref="boundary" :binding="binding" :client="client" :space="space" :node-id="node"/>
      <h3>驱动步骤</h3>
      <p class="muted small">先添加业务事件，再按分片添加水位线。窗口结果可能需要等待所有相关分片推进。有限输入结束时，为每个分片添加结束步骤。</p>
      <ol class="debug-steps"><li v-for="(step,index) in steps" :key="step.key">
        <div class="debug-row"><strong>{{ debugKinds[step.kind] }}</strong>
          <button type="button" class="text-button" :disabled="index===0" @click="move(index,-1)">上移</button>
          <button type="button" class="text-button" :disabled="index+1===steps.length" @click="move(index,1)">下移</button>
          <button type="button" class="text-button" @click="steps.splice(index,1)">移除步骤</button></div>
        <div class="debug-fields">
          <label>步骤 ID<input v-model="step.id" required maxlength="128"></label>
          <label v-if="sourceStep(step.kind)">所属分片<input v-model="step.partition" required></label>
          <label v-if="['WATERMARK','ADVANCE_PROCESSING_TIME'].includes(step.kind)">步骤时间（毫秒）<input v-model="step.millis" required inputmode="numeric"></label>
          <label v-if="!sourceStep(step.kind)">关联样本步骤 ID<input v-model="step.afterData" :required="step.kind==='RELEASE_MOCK_RESPONSE'"></label>
          <label v-if="step.kind==='RELEASE_MOCK_RESPONSE'">模拟区域值<input v-model="step.mockArea" required maxlength="256"></label>
        </div>
        <label v-if="step.kind==='DATA'">业务事件 JSON<textarea v-model="step.event" required spellcheck="false"></textarea></label>
      </li></ol>
      <div class="debug-row"><label>新增步骤类型<select v-model="kind"><option v-for="(name,id) in debugKinds" :key="id" :value="id">{{ name }}</option></select></label>
        <button type="button" class="secondary" :disabled="steps.length>=1024" @click="addStep">添加步骤</button></div>
      <h3>输出断言</h3>
      <div v-for="(row,index) in assertions" :key="row.key" class="debug-assert">
        <div class="debug-fields"><label>记录类型<input v-model="row.recordKind" required></label>
          <label>实体键<input v-model="row.entity" required></label><label>字段名<input v-model="row.field" required></label>
          <label>期望次数<input v-model="row.occurrences" type="number" min="0" required></label></div>
        <label>期望字段值（带类型 JSON）<textarea v-model="row.taggedValue" required spellcheck="false"
          placeholder='{"data":{"value":"样本区"},"kind":"text"}'></textarea></label>
        <button type="button" class="text-button" @click="assertions.splice(index,1)">移除断言</button>
      </div>
      <button type="button" class="secondary" :disabled="assertions.length>=128"
        @click="assertions.push({key:++sequence,recordKind:'',entity:'',field:'',taggedValue:'',occurrences:'1'})">添加断言</button>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <div class="debug-submit"><button class="primary" type="submit">创建隔离会话</button></div>
    </fieldset>
  </form>
</template>
