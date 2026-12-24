<script setup>
import {computed} from 'vue';
import CommandConfirmation from '../shared/CommandConfirmation.vue';
import {actions} from './diagnostics.js';

const props=defineProps({entry:{type:Object,required:true},allowSubmit:Boolean,allowVerify:Boolean,storageWarning:Boolean});
defineEmits(['clear']);
const intent=computed(()=>props.entry.intent);
const titles={...actions,PUBLISH:'发布',START:'启动'};
</script>
<template>
  <CommandConfirmation :command="entry.command" :title="'核对并'+titles[intent.action]"
    :allow-submit="allowSubmit" :allow-verify="allowVerify" @cancel="$emit('clear')">
    <slot v-if="entry.command.state.phase==='READY'"/>
    <p v-if="intent.graphId">规则 {{intent.graphId}} · 修订 R{{intent.graphRevision}} · 控制修订 {{intent.controlRevision}}</p>
    <p v-else>{{intent.runScope}} · {{intent.version}} · 持有代次 {{intent.ownerEpoch}} · 控制修订 {{intent.controlRevision}}</p>
    <code v-if="intent.planFingerprint">{{intent.planFingerprint}}</code>
    <p v-if="storageWarning" role="alert">无法保存查证身份，请记下原请求 ID，并保留本页。</p>
  </CommandConfirmation>
  <button v-if="entry.command.state.phase==='READY'" @click="$emit('clear')">取消操作</button>
  <button v-if="['REJECTED','CONFIRMED'].includes(entry.command.state.phase)" @click="$emit('clear')">结束核对</button>
</template>
