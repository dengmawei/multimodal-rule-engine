<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import RuleCommand from '../run/RuleCommand.vue';
import ScenarioExecution from '../run/ScenarioExecution.vue';
import {RunApi,label} from '../run/diagnostics.js';
import {useRuleCommands} from '../run/rule-commands.js';
import {scenarioBlock,scenarioError,outputLabel,sourceLabel,readCandidate} from '../run/scenario-publication.js';
import {scenarios} from './scenario-plan.js';

const props=defineProps({api:Object,state:Object,enabled:Boolean,reference:String});
const emit=defineEmits(['reference']);
const {signal,navigate}=useWorkspace();
const draft=computed(()=>props.state.draft);
const scope=computed(()=>draft.value.editor.scenarioPlan);
const source=computed(()=>props.state.analysisCurrent?sourceLabel(props.api.space,props.state.scenario):'');
const blocked=computed(()=>scenarioBlock(props.state)||(props.reference&&source.value!==props.reference
  ?'本图选点与本页对照来源不一致，请核对机组与数据流版本。':''));
const result=shallowRef(null),error=ref(''),busy=ref(false);
const row=computed(()=>result.value?.status);
const commands=new RunApi(props.api.client,props.api.space);
const {current,terminal,clear,prepare,storageWarning,caughtUp}=useRuleCommands(
  commands,()=>draft.value.graphId,()=>row.value?.operationId);
const ready=computed(()=>props.enabled&&!signal.aborted&&!blocked.value);
const running=computed(()=>result.value?.running&&row.value.instance==='RUNNING');
const eligible=computed(()=>ready.value&&row.value&&caughtUp(row.value)&&!busy.value);
const action=computed(()=>!result.value?null:!result.value.published?'PUBLISH':
  ['IDLE','STOPPED'].includes(row.value.instance)?'START':null);
const canSubmit=computed(()=>{
  const intent=current.value?.intent;
  return !!(intent&&eligible.value&&intent.action===action.value&&intent.graphId===draft.value.graphId&&
    intent.graphRevision===draft.value.revision&&intent.controlRevision===row.value.controlRevision&&
    intent.planFingerprint===result.value.plan.planFingerprint);
});

let task;
function reset(){
  task?.abort();
  task=null;
  result.value=null;
  busy.value=false;
  error.value='';
  if(current.value?.command.state.phase==='READY')clear();
}
watch([draft,ready,()=>props.state.scenario],reset,{flush:'sync'});
onBeforeUnmount(reset);
async function refresh(){
  if(!ready.value||busy.value)return;
  reset();
  const attempt=task=new AbortController();
  busy.value=true;
  try{
    const value=await readCandidate(props.api,draft.value,attempt.signal);
    if(!attempt.signal.aborted)result.value=value;
  }catch(e){if(!attempt.signal.aborted)error.value=scenarioError(e);}
  finally{if(!attempt.signal.aborted)busy.value=false;}
}
watch(terminal,done=>{if(done)void refresh();});

// 两次命令分别预检和确认。只启动与当前原修订、正式候选指纹一致的已发布版。
async function check(){
  if(current.value||!eligible.value||!action.value)return;
  const attempt=task,phase=action.value,{plan,status}=result.value;
  busy.value=true;
  error.value='';
  try{
    const decision=await props.api.admission(phase,plan);
    if(attempt.signal.aborted||current.value||!ready.value||action.value!==phase)return;
    if(decision.code!==(phase==='PUBLISH'?'PUBLISHABLE':'STARTABLE')){
      error.value=scenarioError(decision);
      return;
    }
    const intent=Object.freeze({...plan,action:phase,requestId:crypto.randomUUID(),controlRevision:status.controlRevision});
    prepare({intent,prior:{instance:status.instance,operationId:status.operationId??null},
      trafficWarning:decision.trafficWarning},()=>canSubmit.value);
  }catch(e){if(!attempt.signal.aborted)error.value=scenarioError(e);}
  finally{if(!attempt.signal.aborted)busy.value=false;}
}
</script>

<template>
  <section class="lifecycle" aria-label="场景正式运行">
    <div class="line">
      <strong>正式运行 · {{scenarios[scope.selection.kind]}} · {{scope.selection.groupId}} · R{{draft.revision}}</strong>
      <button type="button" class="secondary" :disabled="!ready||busy||!!current&&!terminal" @click="refresh">
        {{busy?'核对中…':'核对正式版本'}}
      </button>
    </div>
    <div class="line">
      <span>选点来源 · {{source||'尚未核实为同一数据流'}}</span>
      <template v-if="reference">
        <span>{{reference===source?'与本页对照来源一致':'对照来源 · '+reference}}</span>
        <button type="button" class="text-button" @click="emit('reference','')">清除对照</button>
      </template>
      <button v-else-if="source" type="button" class="text-button" @click="emit('reference',source)">设为本页跨图对照来源</button>
    </div>
    <p v-if="blocked" class="muted">{{blocked}}</p>
    <p v-if="error" role="alert">{{error}}</p>
    <template v-if="result">
      <p>原修订目标 · {{outputLabel(draft)}} · 控制修订 {{row.controlRevision}}</p>
      <p>发布版 {{row.published?.version??'暂无'}} {{result.published?'与本修订一致':'未匹配本修订'}}
        · 父运行 {{row.run?.version??'暂无'}} {{row.instance==='IDLE'?'尚未启动':label(row.instance)}} {{row.operationId}}</p>
      <p v-if="row.run&&!result.running">父运行与本修订不匹配，不能据此启动本图的计算。</p>
      <p v-if="running">父运行已启动。受管计算与通道需分别确认，实际接收另查业务凭证。</p>
      <div class="line">
        <button v-if="action&&!current" type="button" class="primary" :disabled="!eligible" @click="check">
          {{action==='PUBLISH'?'检查并发布原修订':'检查并启动已发布版'}}
        </button>
        <button v-if="row.run" type="button" class="secondary"
          @click="navigate('run',{operation:row.operationId,group:row.run.groupId})">查看父运行</button>
      </div>
      <ScenarioExecution v-if="running&&eligible&&!current" :key="row.operationId"
        :api="api" :draft="draft" :result="result"/>
    </template>
    <RuleCommand v-if="current" :entry="current" :allow-submit="canSubmit" :allow-verify="!signal.aborted"
      :storage-warning="storageWarning" @clear="clear">
      <p>{{scope.selection.groupId}} · {{outputLabel(draft)}}</p>
      <p>选点来源 · {{source||'请逐项核对'}}</p>
      <p>{{current.intent.action==='PUBLISH'?'冻结本修订、包、成员和目标，不自动启动。':'只启动已发布的父运行，尚未签发受管计算或推进通道。'}}</p>
      <p v-if="current.trafficWarning">吞吐未知，未作流量估算。</p>
    </RuleCommand>
  </section>
</template>

<style scoped>
.lifecycle{border:1px solid var(--line);border-radius:7px;padding:12px 14px;margin-bottom:12px;overflow-wrap:anywhere}
.line{display:flex;align-items:center;gap:.8rem;flex-wrap:wrap}
p{margin:.45rem 0}
[role=alert]{color:var(--amber)}
</style>
