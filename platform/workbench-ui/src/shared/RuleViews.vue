<script setup>
import {computed} from 'vue';

const props=defineProps({binding:{type:Object,required:true},modelValue:String});
defineEmits(['update:modelValue']);
const tabs={business:'业务配置',canvas:'编排画布',trial:'隔离试算',output:'结果输出',release:'发布与启动'};
const current=computed(()=>props.modelValue||(props.binding.template?'business':'canvas'));
</script>
<template>
  <div class="rule-views">
    <div role="group" aria-label="规则视图">
      <button v-for="(title,id) in tabs" :key="id" :aria-pressed="current===id"
        :aria-label="title+'视图'" @click="$emit('update:modelValue',id)">{{title}}</button>
      <span>{{binding.graphId}} · 修订 {{binding.graphRevision}}</span>
    </div>
    <slot :name="current" :binding="binding">
      <p v-if="current!=='canvas'" class="muted">
        {{tabs[current]}}沿用本修订。{{current==='business'?'请在下方查看业务参数与节点。':'此处尚未接入专项面板。'}}
      </p>
    </slot>
  </div>
</template>
<style scoped>
.rule-views{background:var(--surface);border-bottom:1px solid var(--line);overflow-wrap:anywhere}
[role=group]{display:flex;align-items:center;flex-wrap:wrap;gap:3px;padding:4px var(--row)}
button{border:0;background:none;color:var(--muted);padding:6px 12px}
button[aria-pressed=true]{background:var(--tint);color:var(--cyan);font-weight:700}
span{margin-left:auto;color:var(--muted);font-size:13px}
p{margin:0;padding:6px var(--gap) 10px}
</style>
