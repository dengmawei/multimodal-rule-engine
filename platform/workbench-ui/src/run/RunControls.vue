<script>
const operationsBySession=new WeakMap();
</script>
<script setup>
import {computed,onBeforeUnmount,shallowReactive,watch} from 'vue';
import CommandConfirmation from '../shared/CommandConfirmation.vue';
import {createCommand} from '../shared/command.js';
import {useWorkspace} from '../shell/workspace.js';
import TransferReport from './TransferReport.vue';
import {actions,intentFor,permits,transfers,transferable} from './diagnostics.js';

const props=defineProps({row:Object,monitor:{type:Object,required:true}});
const {signal}=useWorkspace();
// 同一运行的多个机组共用一个控制请求。其他运行不被这一请求锁住。
if(!operationsBySession.has(signal))operationsBySession.set(signal,shallowReactive(new Map()));
const commands=operationsBySession.get(signal);
const scope=computed(()=>props.row && JSON.stringify([props.row.operationId,props.row.runScope]));
const current=computed(()=>commands.get(scope.value));
const live=computed(()=>props.row && props.monitor.phase==='LIVE');
const allowed=computed(()=>live.value ? Object.keys(actions).filter(a=>props.row.actions.includes(a)&&
  (!Object.hasOwn(transfers,a)||transferable(props.row,a))) : []);
const canSubmit=computed(()=>live.value && current.value && permits(props.row,current.value.intent));
function clear() {
  current.value?.command.dispose();
  commands.delete(scope.value);
}
function prepare(action) {
  if (!allowed.value.includes(action) || current.value) return;
  const intent=intentFor(props.row,action,crypto.randomUUID());
  const destination=props.row[action]?.to;
  const api=props.monitor.api;
  const command=createCommand({
    requestId:intent.requestId,signal,timeoutMs:Object.hasOwn(transfers,action)?85000:12000,
    submit:()=>current.value?.intent===intent && canSubmit.value ? api.command(intent,false,destination) : null,
    verify:()=>api.command(intent,true,destination)
  });
  commands.set(scope.value,{intent,command,destination});
}
// 离开页面只取消尚未确认的意图。未决命令由空间会话保留，重新打开同一运行后仍只能查证。
watch(scope,(_,old)=>{
  const previous=commands.get(old);
  if (previous?.command.state.phase==='READY') {
    previous.command.dispose();
    commands.delete(old);
  }
});
watch(()=>current.value?.command.state.phase,phase=>{
  if (['CONFIRMED','REJECTED'].includes(phase) && props.monitor.phase==='LIVE') props.monitor.resume();
});
watch(canSubmit,ok=>{
  if (!ok && current.value?.command.state.phase==='READY') clear();
});
onBeforeUnmount(()=>{
  if(['READY','CONFIRMED','REJECTED'].includes(current.value?.command.state.phase))clear();
});
</script>
<template>
  <section v-if="row" class="obs-line obs-commands" aria-label="运维操作">
    <h3>运维操作</h3>
    <TransferReport :row="row"/>
    <template v-if="!current">
      <button v-for="action in allowed" :key="action" class="secondary" @click="prepare(action)">{{actions[action]}}</button>
      <span class="muted">{{allowed.length?'操作影响该规则的全部机组，提交前请核对版本。':'当前仅可观察。'}}</span>
    </template>
    <template v-else>
      <CommandConfirmation :command="current.command" :title="'核对并'+actions[current.intent.action]"
        :allow-submit="canSubmit" :allow-verify="!!live" @cancel="clear">
        <p>将{{actions[current.intent.action]}}，影响该运行的全部机组。{{current.intent.action==='STOP'?'停止后不能直接恢复。':''}}</p>
        <p v-if="current.destination">接续到 {{current.destination}}，继承最新提交的成员状态和来源位置，不补发历史结果。</p>
        <p>{{current.intent.runScope}} · {{current.intent.version}} · 持有代次 {{current.intent.ownerEpoch}} · 控制修订 {{current.intent.controlRevision}}</p>
      </CommandConfirmation>
      <button v-if="current.command.state.phase==='READY'" @click="clear">取消操作</button>
      <button v-if="['REJECTED','CONFIRMED'].includes(current.command.state.phase)" @click="clear">结束核对</button>
    </template>
  </section>
</template>
