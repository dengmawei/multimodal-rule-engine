<script setup>
import {computed,ref,watch} from 'vue';
import {pointIntent,pointScope} from './point-scope.js';

const props = defineProps({target:{type:Object,required:true},intent:Object,writable:Boolean});
const emit = defineEmits(['change']);
const showAll = ref(false);
const scope = computed(() => pointScope(props.target,props.intent));
const rows = computed(() => props.target.candidates.filter(row =>
  showAll.value || !scope.value.reuse.includes(row.assetId)));
watch(() => props.target, () => showAll.value = false);
function update(create, excluded) {
  if (props.writable) emit('change',pointIntent(props.target,create,excluded));
}
function toggle(id) {
  const {create,excluded} = scope.value;
  update(create.filter(item => item !== id),
    excluded.includes(id) ? excluded.filter(item => item !== id) : [...excluded,id]);
}
const status = {DIRECT:'已有直报',MISSING:'缺少实例点',UNBOUND:'已预建',BOUND:'已有来源'};
</script>

<template>
  <section aria-label="测点候选清单" class="candidates">
    <h3>随发布建点 · 范围 R{{target.scopeRevision}}</h3>
    <p>拟复用 {{scope.reuse.length}} · 拟新建 {{scope.create.length}} · 排除 {{scope.excluded.length}} · 冲突 {{scope.conflict.length}}</p>
    <div class="choices">
      <div v-for="row in rows" :key="row.assetId">
        <span>{{row.assetId}} · {{row.businessPointId}} · {{status[row.status] || '来源未知'}}
          {{row.compatible!==true?' · 不兼容':''}}
          {{scope.create.includes(row.assetId) ? ' · 拟新建' : ''}}</span>
        <button type="button" :disabled="!writable" @click="toggle(row.assetId)">
          {{scope.excluded.includes(row.assetId) ? '恢复' : '排除'}} {{row.assetId}}
        </button>
      </div>
    </div>
    <button type="button" @click="showAll=!showAll">{{showAll ? '只看待处理及排除项' : '查看全部对象'}}</button>
    <button v-if="scope.missing.length" type="button" :disabled="!writable"
      @click="update([...scope.create,...scope.missing],scope.excluded)">确认随发布建点 {{scope.missing.length}} 个</button>
    <button v-if="scope.create.length" type="button" :disabled="!writable" @click="update([],scope.excluded)">撤销拟新建</button>
    <p>仅记录本节点意图。草稿和试算不建点，排除对象不改变下游成员。</p>
  </section>
</template>

<style scoped>
.candidates{border-top:1px solid var(--line);padding-top:16px}
.choices{max-height:240px;overflow:auto;margin-bottom:12px}
.choices>div{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;padding:6px;background:var(--raised)}
.candidates>button{margin:0 8px 10px 0}
</style>
