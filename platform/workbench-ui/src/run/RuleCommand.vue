<script setup>
import {computed,ref,watch} from 'vue';
import CommandConfirmation from '../shared/CommandConfirmation.vue';
import {actions} from './diagnostics.js';

const props=defineProps({entry:{type:Object,required:true},allowSubmit:Boolean,allowVerify:Boolean,storageWarning:Boolean,
  business:Boolean});
defineEmits(['clear']);
const intent=computed(()=>props.entry.intent);
const details=ref(false);
watch(intent,()=>details.value=false);
const titles={...actions,PUBLISH:'发布',START:'启动'};
</script>
<template>
  <CommandConfirmation :command="entry.command" :title="'核对并'+titles[intent.action]"
    :allow-submit="allowSubmit" :allow-verify="allowVerify" @cancel="$emit('clear')">
    <slot v-if="entry.command.state.phase==='READY'"/>
    <p v-if="intent.graphId">规则 {{intent.graphId}} · 修订 R{{intent.graphRevision}}</p>
    <p v-else>{{intent.runScope}} · {{intent.version}}</p>
    <button v-if="business" type="button" class="secondary" :aria-expanded="details" @click="details=!details">
      {{details?'收起命令详情':'查看命令详情'}}
    </button>
    <template v-if="!business||details">
      <p><template v-if="intent.ownerEpoch">持有代次 {{intent.ownerEpoch}} · </template>控制修订 {{intent.controlRevision}}</p>
      <code v-if="intent.planFingerprint">{{intent.planFingerprint}}</code>
    </template>
    <p v-if="storageWarning" role="alert">无法保存查证身份，请记下原请求 ID，并保留本页。</p>
  </CommandConfirmation>
  <button v-if="entry.command.state.phase==='READY'" @click="$emit('clear')">取消操作</button>
  <button v-if="['REJECTED','CONFIRMED'].includes(entry.command.state.phase)" @click="$emit('clear')">结束核对</button>
</template>
