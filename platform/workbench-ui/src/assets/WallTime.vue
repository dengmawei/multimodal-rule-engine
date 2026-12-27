<script setup>
import {computed,ref,watch} from 'vue';
import {possibilities,wall,zoned} from './production-calendar.js';

const props=defineProps({modelValue:String,zone:String,title:String,path:String});
const emit=defineEmits(['update:modelValue']);
const local=ref(''),offset=ref('');
const choices=computed(()=>{
  try{return possibilities(local.value,props.zone);}
  catch{return [];}
});

watch(()=>[props.modelValue,props.zone],()=>{
  if(!props.modelValue)return;
  try{
    local.value=wall(props.modelValue,props.zone);
    offset.value=zoned(props.modelValue,props.zone).offset;
  }catch{ local.value=''; }
},{immediate:true});
function update(preferred=''){
  const options=choices.value;
  const choice=options.length===1?options[0]:options.find(o=>o.offset===preferred);
  offset.value=choice?.offset??'';
  emit('update:modelValue',choice?String(choice.epochMilliseconds):'');
}
</script>
<template>
  <div class="wall-time">
    <label>{{title}}
      <input type="datetime-local" step="any" :data-path="path" v-model.lazy="local" @change="update()"/>
    </label>
    <label v-if="choices.length>1">时区偏移
      <select v-model="offset" @change="update(offset)">
        <option disabled value="">请选择</option>
        <option v-for="option in choices" :key="option.offset">{{option.offset}}</option>
      </select>
    </label>
    <small v-if="!choices.length" class="danger">请填写时区内存在的时刻</small>
  </div>
</template>
<style scoped>
.wall-time label{display:grid;gap:3px}
.wall-time input{min-width:0;width:100%;font-variant-numeric:tabular-nums}
</style>
