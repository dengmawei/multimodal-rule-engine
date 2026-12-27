<script setup>
import {computed,ref} from 'vue';
const props=defineProps({options:{type:Object,required:true},config:{type:Object,required:true},writable:Boolean});
defineEmits(['apply']);
const roles=Array.isArray(props.config.roles)?props.config.roles:[];
const ids=ref(roles.filter(r=>props.options.roles.some(o=>o.id===r?.id&&o.unit===r?.unit)).map(r=>r.id));
const missing=computed(()=>roles.filter(r=>!props.options.roles.some(o=>o.id===r?.id&&o.unit===r?.unit)));
const stale=computed(()=>props.config.snapshot!=null&&props.config.snapshot!==props.options.snapshot);
</script>

<template>
  <fieldset :disabled="!writable||stale" class="point-ports">
    <legend>测点端口 · {{options.snapshot}}</legend>
    <p v-if="stale" class="error">快照已变化，请核对原绑定。</p>
    <p v-if="missing.length" class="error">原测点或单位已失效。请核对并重新选择，原连线将保留。</p>
    <label v-for="role in options.roles" :key="role.id">
      <input v-model="ids" type="checkbox" :value="role.id"> {{role.label}} · {{role.unit}}
      <small>{{role.id}}</small>
    </label>
    <p v-if="!options.roles.length">当前快照没有可选测点。</p>
    <button class="secondary" :disabled="!ids.length||ids.length>32"
      @click="$emit('apply',ids)">应用测点</button>
  </fieldset>
</template>

<style scoped>
.point-ports{margin:12px 0;padding:8px 10px;border:1px solid var(--line);border-radius:6px;min-width:0;font-size:13px;overflow-wrap:anywhere}
.point-ports legend{font-weight:600}
.point-ports label input[type=checkbox]{width:auto;vertical-align:middle}
.point-ports small{display:block;padding-left:22px;color:var(--muted)}
</style>
