<script setup>
import {onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {powerTargets} from '../energy/power-target.js';
import {alarmTargets} from '../alarm/delivery.js';

const props=defineProps({api:Object,group:String,members:Array,alarm:Boolean,requireChoice:Boolean,disabled:Boolean});
const emit=defineEmits(['choose']);
const rows=shallowRef([]),selected=ref(''),loading=ref(false),message=ref('');
let sequence=0;

// null 表示审计，未选择或目录失效时禁止生成。选择只带身份与版本，资源摘要归服务端。
function choose(){
  const row=rows.value.find(item=>key(item)===selected.value);
  emit('choose',selected.value==='audit'?null:row?{id:row.id,bindingRevision:row.bindingRevision}:undefined);
}
const key=row=>row.id+'/'+row.bindingRevision;
function clear(audit){
  sequence++;
  rows.value=[];
  message.value='';
  loading.value=false;
  selected.value=audit?'audit':'';
  choose();
}
watch(()=>props.group,()=>clear(!props.requireChoice),{immediate:true,flush:'sync'});
onBeforeUnmount(()=>sequence++);

async function refresh(){
  if(!props.group||props.disabled||loading.value)return;
  clear(false);
  const ticket=sequence,group=props.group;
  loading.value=true;
  try{
    const directory=await props.api.outputDirectory();
    if(ticket!==sequence||group!==props.group)return;
    rows.value=(props.alarm?alarmTargets:powerTargets)(directory,props.api.space,group,props.members);
    if(!rows.value.length)message.value=props.alarm?'当前机组没有匹配完整告警事件的 HTTP 目标，请核对授权和事件字段。'
      :'当前机组没有匹配完整积分事件的 HTTP 目标。请核对授权和字段单位。';
  }catch(error){
    if(ticket===sequence)message.value=error.status===403?'无权读取目标目录，请核对空间权限。':'目标目录不可用，请重新读取。';
  }finally{if(ticket===sequence)loading.value=false;}
}
</script>

<template>
  <label>{{alarm?'告警事件目标':'功率终点'}}
    <select v-model="selected" :disabled="disabled||loading" required @change="choose">
      <option value="" disabled>请选择本组终点</option>
      <option value="audit">{{alarm?'不外发，保留计数审计':'仅审计，不外发'}}</option>
      <option v-for="row in rows" :key="key(row)" :value="key(row)">HTTP · {{row.id}} · R{{row.bindingRevision}}</option>
    </select>
  </label>
  <button type="button" class="secondary" :disabled="disabled||loading||!group" @click="refresh">
    {{loading?'读取中…':'读取 HTTP 目标'}}
  </button>
  <span v-if="message" role="alert">{{message}}</span>
</template>
