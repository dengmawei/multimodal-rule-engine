<script setup>
import {computed,watch} from 'vue';
import RuleCommand from './RuleCommand.vue';
import {useRuleCommands} from './rule-commands.js';
import TransferReport from './TransferReport.vue';
import {actions,intentFor,permits,transfers,transferable,transferPrior} from './diagnostics.js';

const props=defineProps({row:Object,monitor:{type:Object,required:true}});
const {current,terminal,prepare:stage,clear,storageWarning,caughtUp}=useRuleCommands(
  props.monitor.api,()=>props.row?.graphId,()=>props.row?.operationId);
const live=computed(()=>props.row && props.monitor.phase==='LIVE'&&caughtUp(props.row));
const allowed=computed(()=>live.value ? Object.keys(actions).filter(a=>props.row.actions.includes(a)&&
  (!Object.hasOwn(transfers,a)||transferable(props.row,a))) : []);
const canSubmit=computed(()=>live.value && current.value?.intent.operationId &&
  permits(props.row,current.value.intent) && current.value.destination===props.row[current.value.intent.action]?.to);

function prepare(action) {
  if (!allowed.value.includes(action) || current.value) return;
  const intent=intentFor(props.row,action,crypto.randomUUID());
  stage({intent,destination:props.row[action]?.to,prior:transfers[action]?transferPrior(props.row):undefined},()=>canSubmit.value);
}
watch(terminal,done=>{
  if (done && props.monitor.phase==='LIVE') props.monitor.resume();
});
watch(canSubmit,ok=>{
  if (!ok && current.value?.command.state.phase==='READY') clear();
});
</script>
<template>
  <section v-if="row" class="obs-line obs-commands" aria-label="运维操作">
    <h3>运维操作</h3>
    <p v-if="!caughtUp(row)" role="status">交接已确认，等待各分区进度更新，请刷新观测。</p>
    <TransferReport v-else :row="row" :pending="current" :live="!!live" :refreshing="monitor.loading" @refresh="monitor.refresh"/>
    <template v-if="!current">
      <button v-for="action in allowed" :key="action" class="secondary" @click="prepare(action)">{{actions[action]}}</button>
      <span class="muted">{{allowed.length?'操作影响该规则的全部机组，提交前请核对版本。':'当前仅可观察。'}}</span>
    </template>
    <template v-else>
      <RuleCommand :entry="current" :allow-submit="!!canSubmit" :allow-verify="!!live"
        :storage-warning="storageWarning" @clear="clear">
        <p>将{{actions[current.intent.action]}}，影响该运行的全部机组。{{current.intent.action==='STOP'?'停止后不能直接恢复。':''}}</p>
        <p v-if="current.destination">接续到 {{current.destination}}，继承最新提交的成员状态和来源位置，不补发历史结果。</p>
      </RuleCommand>
    </template>
  </section>
</template>
