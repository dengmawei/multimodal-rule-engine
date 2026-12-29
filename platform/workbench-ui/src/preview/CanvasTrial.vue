<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {draftRevision} from '../graph/form-model.js';
import {openSavedTrial,savedTrialPlan} from './saved-trial.js';
import {createTrialSession} from './trial-session.js';
import {scenarioMaterial} from './window-script.js';
import {powerAttachment} from '../graph/energy/power-target.js';
import {alarmAttachment} from '../graph/alarm/delivery.js';
import IsolatedTrial from './IsolatedTrial.vue';

const props=defineProps({state:Object,space:String,client:Object,active:Boolean});
defineEmits(['locate']);
const base=computed(()=>draftRevision(props.space,props.state));
const ready=computed(()=>{
  const s=props.state;
  return props.active&&!s.dirty&&!s.conflict&&!s.pending&&!s.saving&&s.analysisCurrent
    &&(!Object.hasOwn(s.draft.graph,'alarmDelivery')||s.scenario?.kind==='ALARM'
      &&alarmAttachment(s.draft.graph,s.draft.editor.scenarioPlan))
    &&s.scenario?.status==='PRECHECKED'&&(['WINDOW','ALARM','METER'].includes(s.scenario.kind)
      ||s.scenario.kind==='POWER'&&powerAttachment(s.draft.graph,s.draft.editor.scenarioPlan))
    &&s.analysis?.status==='PARTIAL'&&!s.analysis.plan;
});
const missing=computed(()=>props.state.analysis?.diagnostics?.find(d=>d.code==='SCENARIO_TRIAL_SOURCE_REQUIRED'));
const plan=shallowRef(null),session=shallowRef(null),error=ref(''),busy=ref(false);
const sample=ref('');
const pending=computed(()=>['SUBMITTING','VERIFYING','UNCONFIRMED'].includes(session.value?.state.command?.state.phase));
let owner;

function reset(message=''){
  owner?.abort();
  owner=null;
  plan.value=session.value=null;
  sample.value='';
  busy.value=false;
  error.value=message;
}
function denied(){
  reset('隔离试算未获授权或权限已撤回，请重新核验。');
}

// 切换规则视图不丢原号。修改、重新预检或换修订立即清除报告，未知提交仍只允许按原号查证。
watch([ready,()=>base.value.revision,()=>base.value.localRevision,()=>props.state.scenario],()=>{
  if(!owner)return;
  if(pending.value){
    session.value.update({base:base.value,authorized:true,saved:false});
    plan.value=null;
  }else reset('草稿或预检已变化，旧报告失效。');
});
onBeforeUnmount(()=>reset());

async function verify(file){
  if(!ready.value||busy.value||pending.value)return;
  const approved=plan.value;
  reset();
  owner=new AbortController();
  const {signal}=owner;
  const {client,state}=props;
  const revision=base.value;
  busy.value=true;
  try{
    if(!file){
      const result=await savedTrialPlan(client,revision,signal);
      if(!signal.aborted)plan.value=result;
      return;
    }
    const material=await scenarioMaterial(file,approved.plan,state.draft.graph,state.scenario,state.draft.editor.scenarioPlan);
    if(signal.aborted)return;
    const context={base:revision,saved:true,authorized:true};
    const service=await openSavedTrial({client,context,material,signal});
    if(signal.aborted)return;
    const trial=createTrialSession({service,signal,onDenied:()=>{if(!signal.aborted)denied();}});
    trial.update(context);
    if(!trial.replace(material.steps))throw new Error('SCRIPT_MISMATCH');
    plan.value=approved;
    sample.value=[material.sampleVersion,material.clockScriptId,material.expectationId].join(' / ');
    session.value=trial;
  }catch(e){
    if(signal.aborted)return;
    if([401,403].includes(e.status))return denied();
    if(e.code==='GRAPH_PLAN_NOT_VALID'&&state.scenario?.kind==='POWER')
      error.value='当前修订缺少功率隔离试算依据。请按分钟配置重新保存并核验，发布依据不能用于试算。';
    else if(e.status===409)error.value='隔离准入被拒绝（409 · '+e.code+'），请核对来源、修订和离线材料。';
    else if(e.status||!file)error.value='隔离计划未能核验，请检查接口与当前修订。';
    else error.value='脚本格式、来源或计划与当前修订不匹配，未提交。';
  }finally{
    if(!signal.aborted)busy.value=false;
  }
}
function load(event){
  const file=event.target.files[0];
  event.target.value='';
  if(file)void verify(file);
}
</script>

<template>
  <section class="canvas-trial" :aria-label="({ALARM:'告警与计数隔离核验',METER:'表计班次与自然日隔离核验',
      POWER:'功率分钟积分隔离核验'})[state.draft.editor.scenarioPlan.selection.kind]??'同窗隔离核验'">
    <header>
      <strong>隔离试算 · 修订 {{base.revision}}</strong>
      <button class="secondary" :disabled="!ready||busy||pending" @click="verify(null)">核验隔离计划</button>
      <span v-if="busy" role="status">正在核对当前主体和修订…</span>
      <span v-else-if="!ready">请保存草稿并完成当前修订的场景预检。</span>
    </header>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-if="state.draft.graph.alarmDelivery">保留告警目标、事件映射和计数审计，仅收集隔离结果，不发送 HTTP 请求。正式运行需单独确认。</p>
    <p v-if="state.scenario?.kind==='POWER'">仅回放带工作台来源的分钟积分图。按设备分别核对可信进度，保留原终点，只收集试算结果，不向 HTTP 发送。</p>
    <button v-if="missing" class="text-button" @click="$emit('locate',{nodeId:missing.nodeId,focusPort:missing.portId})">
      缺少受信来源 · 定位 {{missing.nodeId}} / {{missing.portId}}　{{missing.fieldPath}}
    </button>
    <template v-if="plan">
      <p v-if="!session">{{plan.explanation}} · {{plan.requiredCapabilities.join('、')}}</p>
      <p class="muted">仅在本机读取配套脚本。提交时只引用目录版本，改动的步骤须匹配授权原件。报告回读还会核对原件摘要。</p>
      <p v-if="sample">本地脚本　{{sample}}</p>
      <label>{{sample?'更换脚本':'离线样本与时钟脚本'}} <input type="file" accept=".json" :disabled="busy||pending" @change="load"></label>
    </template>
    <IsolatedTrial v-if="session" :session="session" @locate="$emit('locate',$event)"/>
  </section>
</template>

<style scoped>
.canvas-trial{padding:var(--gap);background:var(--surface);border:1px solid var(--line);overflow-wrap:anywhere}
header,label{display:flex;flex-wrap:wrap;align-items:center;gap:12px}
input{min-width:0;max-width:100%}
[role=alert]{color:var(--red)}
</style>
