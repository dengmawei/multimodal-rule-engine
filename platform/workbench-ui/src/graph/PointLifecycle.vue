<script setup>
import {computed,nextTick,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import TransferReport from '../run/TransferReport.vue';
import ReleaseReview from '../run/ReleaseReview.vue';
import {preferences,releaseBlock,matchesDraft} from '../run/release-review.js';
import {RunApi,label,transfers,transferable,transferPrior,intentFor} from '../run/diagnostics.js';
import RuleCommand from '../run/RuleCommand.vue';
import {useRuleCommands} from '../run/rule-commands.js';
import {admissionMessage,checkTargets} from './admission.js';
import {readFailure} from '../shared/interaction.js';

const props=defineProps({api:Object,draft:Object,active:Boolean,fingerprint:String,dirty:Boolean,
  resultRule:Boolean,analysis:Object,pointReady:{type:Boolean,default:true}});
const {signal,navigate}=useWorkspace();
const api=new RunApi(props.api.client,props.api.space);
const graph=props.draft.graphId;
const data=shallowRef(null),panel=ref(null);
const {current:pending,terminal,clear,prepare:stage,storageWarning,caughtUp}=useRuleCommands(
  api,()=>graph,()=>data.value?.operationId);
const loading=ref(false),notice=ref('');
const checking=ref(false),decision=shallowRef(null);
let sequence=0,attempt=0;
const preference=ref('BALANCED');
const selected=computed(()=>data.value?.releaseReview?.choices.find(item=>item.preference===preference.value));
const blocked=computed(()=>data.value?releaseBlock(data.value,selected.value,props.draft,props.fingerprint):'');
const choice=computed(()=>matchesDraft(data.value?.releaseReview,selected.value,props.draft,props.fingerprint)
  ?selected.value:null);
// 偏好选择绑定已编译的完整计划，不在浏览器拼分区参数或修改保存稿。
const candidate=computed(()=>choice.value?.review.data.candidate.planFingerprint??props.fingerprint);
const same=computed(()=>data.value?.published?.graphRevision===props.draft.revision&&
  data.value?.published?.planFingerprint===candidate.value);
const publishable=computed(()=>props.pointReady&&props.fingerprint&&!props.dirty&&!same.value&&!blocked.value);
const startable=computed(()=>data.value?.published&&['IDLE','STOPPED'].includes(data.value.instance)&&
  (!data.value.releaseReview||data.value.releaseReview.actions.includes('START')));

function eligible(action){
  if(!props.active||!data.value||!caughtUp(data.value)||loading.value||signal.aborted)return false;
  if(action==='PUBLISH')return !!publishable.value;
  if(action==='START')return !!startable.value;
  return Object.hasOwn(transfers,action)&&transferable(data.value,action);
}
const canSubmit=computed(()=>{
  const entry=pending.value;
  if(!entry||checking.value||!eligible(entry.intent.action))return false;
  const {intent,destination}=entry;
  const row=data.value;
  if(row.controlRevision!==intent.controlRevision)return false;
  if(destination)return row[intent.action]?.to===destination&&row.operationId===intent.operationId&&
    row.ownerEpoch===intent.ownerEpoch&&row.run?.version===intent.version;
  if(intent.action==='PUBLISH')return intent.graphRevision===props.draft.revision&&
    intent.planFingerprint===candidate.value;
  return intent.graphRevision===row.published.graphRevision&&intent.planFingerprint===row.published.planFingerprint;
});

function invalidate(){
  ++attempt;
  checking.value=false;
  decision.value=null;
  if(pending.value?.command.state.phase==='READY')clear();
}
async function refresh(){
  if(!props.active||signal.aborted)return;
  invalidate();
  const ticket=++sequence;
  loading.value=true;
  notice.value='';
  try{
    const value=await props.api.pointVersions(graph);
    if(ticket===sequence)data.value=value;
  }catch(error){
    if(ticket===sequence){
      data.value=null;
      notice.value=readFailure(error)==='DENIED'?'没有运行控制权限。':'未取得正式版本，请重新查询。';
    }
  }finally{if(ticket===sequence)loading.value=false;}
}
// 发布核对保存稿，启动只认已发布修订。旧均温版本可独立于新草稿启动，由控制端核验原持有引用。
async function prepare(action){
  if(pending.value||checking.value||!eligible(action))return;
  const row=data.value;
  const publish=action==='PUBLISH';
  if(Object.hasOwn(transfers,action)){
    const intent=intentFor({...row,runScope:row.operationId,version:row.run.version},action,crypto.randomUUID());
    stage({intent,destination:row[action].to,prior:transferPrior(row)},()=>canSubmit.value);
    return;
  }
  const version=publish?null:row.published;
  const input={graphId:graph,graphRevision:publish?props.draft.revision:version.graphRevision,
    planFingerprint:publish?candidate.value:version.planFingerprint};
  if(props.resultRule||publish||same.value||row.releaseReview){
    const ticket=++attempt;
    checking.value=true;
    decision.value=null;
    let result;
    try{
      if(publish&&props.resultRule){
        const targets=await props.api.outputTargets();
        if(ticket!==attempt)return;
        result=checkTargets(props.api.space,props.draft,props.analysis,targets);
      }
      if(!result)result=await props.api.admission(action,input);
    }catch(error){
      result={code:readFailure(error)==='DENIED'?'SCOPE_DENIED':error?.code||'RESULT_UNKNOWN'};
    }
    if(ticket!==attempt)return;
    checking.value=false;
    if(pending.value||row!==data.value||!eligible(action))return;
    const passed=result.code===(publish?'PUBLISHABLE':'STARTABLE')&&Array.isArray(result.nodeIds);
    decision.value={action,revision:input.graphRevision,passed,result};
    if(!passed)return;
  }
  const intent=Object.freeze({...input,action,requestId:crypto.randomUUID(),controlRevision:row.controlRevision});
  const prior={instance:row.instance,operationId:row.operationId??null};
  stage({intent,version,prior},()=>canSubmit.value);
}
watch(terminal,done=>{if(done)refresh();});
watch(()=>[props.draft,props.fingerprint,props.pointReady,props.dirty,preference.value],invalidate,{flush:'sync'});
watch(()=>[props.active,props.draft.revision],()=>{
  ++sequence;
  loading.value=false;
  data.value=null;
  invalidate();
  if(props.active&&panel.value?.open)refresh();
});
onBeforeUnmount(()=>{
  sequence++;
  ++attempt;
});
defineExpose({async open(){
  panel.value.open=true;
  await nextTick();
  panel.value.scrollIntoView({block:'nearest'});
}});
</script>
<template>
  <details class="point-versions" ref="panel" @toggle="panel?.open&&!loading&&refresh()" data-testid="point-versions">
    <summary>版本与启停</summary>
    <div class="version-head">
      <strong>可编辑草稿 R{{draft.revision}}{{dirty?' · 本地有修改':''}}</strong>
      <button class="secondary" :disabled="loading||!!pending&&!terminal" @click="refresh">重查版本</button>
    </div>
    <p v-if="loading" role="status">正在核对正式版本…</p>
    <p v-else-if="notice" role="alert">{{notice}}</p>
    <p v-if="data&&!caughtUp(data)" role="status">交接已确认，等待各分区进度更新，请重查版本。</p>
    <template v-else-if="data">
      <div class="version-pair">
        <div v-for="(title,key) in {published:'已发布',run:'运行实例'}" :key="key" class="version">
          <strong>{{title}} · {{data[key]?.version??'暂无'}}</strong>
          <template v-if="data[key]">
            <span>修订 R{{data[key].graphRevision}} · 快照 R{{data[key].snapshotRevision}}</span>
            <span>{{data[key].members.join('、')}} → {{data[key].targets.join('、')}}</span>
            <small v-if="key==='run'">{{label(data.instance)}} · {{data.reason||data.run.id}}</small>
            <div class="difference" v-for="change in data[key].changes" :key="change.code">
              <strong>成员或绑定已变化，仍用原快照</strong>
              <span v-for="(name,field) in {added:'新增',removed:'移除',missing:'缺绑',bindingChanges:'绑定变化'}" :key="field">
                <template v-if="change[field].length">{{name}} {{change[field].join('、')}}</template>
              </span>
            </div>
          </template>
        </div>
      </div>
      <p v-if="data.published&&(dirty||draft.revision!==data.published.graphRevision)">草稿已变化，启动仍使用已发布修订。</p>
      <ReleaseReview v-if="!dirty&&fingerprint" :row="data" :draft="draft" :choice="choice"
        :blocked="blocked" :preference="preference" :locked="!!pending||checking||loading" @select="preference=$event"/>
      <TransferReport :row="data" :pending="pending" :live="active" :refreshing="loading" business @refresh="refresh"/>
      <p v-if="checking" role="status">正在核对计划、绑定与执行权限…</p>
      <div v-else-if="decision" :class="decision.passed?'admitted':'not-ready'" role="status">
        <strong>{{decision.action==='PUBLISH'?'发布':'启动'}}检查 · R{{decision.revision}} · {{decision.passed?'通过':'未就绪'}}</strong>
        <p>{{decision.result.detail||admissionMessage(decision.result.code)}}</p>
        <p v-if="decision.result.nodeIds?.length">涉及节点 {{decision.result.nodeIds.join('、')}}</p>
        <p v-if="decision.result.missing?.length">缺绑 {{decision.result.missing.join('、')}}</p>
        <small v-if="decision.result.trafficWarning">吞吐未知，未作流量估算。</small>
        <button v-if="!decision.passed&&!pending&&eligible(decision.action)" class="secondary"
          @click="prepare(decision.action)">手动重试检查</button>
      </div>
      <p v-else-if="!pending&&!same&&!pointReady" class="muted">暂不可发布，请先完成写权与依赖预检。</p>
      <p v-if="resultRule&&startable" class="muted">上游未绑定时禁止启动。已绑定但尚未启动时，下游可等待首个有效值。</p>
      <template v-if="!pending&&!checking">
        <template v-for="(name,action) in transfers" :key="action">
          <button class="primary" v-if="transferable(data,action)" :disabled="loading" @click="prepare(action)">{{name}}</button>
        </template>
        <button v-if="publishable&&decision?.action!=='PUBLISH'" class="secondary" :disabled="loading" @click="prepare('PUBLISH')">发布此修订</button>
        <button v-if="startable&&decision?.action!=='START'" class="primary" :disabled="loading" @click="prepare('START')">启动已发布版</button>
        <button v-if="data.run" class="secondary" @click="navigate('run',{operation:data.operationId??data.run.id,group:data.run.groupId})">查看进度与运维操作</button>
      </template>
    </template>
    <template v-if="pending">
      <RuleCommand business :entry="pending" :allow-submit="!!canSubmit" :allow-verify="active"
        :storage-warning="storageWarning" @clear="clear();decision=null">
        <p v-if="pending.destination">{{pending.intent.version}} → {{pending.destination}}。
          按生效时的最新提交接续，保留旧交付责任，不补发历史结果。即使没有输出也继承已提交的成员状态。</p>
        <p v-else-if="pending.version">启动 {{pending.version.version}}，按快照 R{{pending.version.snapshotRevision}}
          消费正式来源并申请写权。{{pending.version.members.join('、')}} → {{pending.version.targets.join('、')}}
          <template v-if="pending.version.preference"> · 运行偏好 {{preferences[pending.version.preference]}}</template>
        </p>
        <template v-else>
          <p v-if="choice">运行偏好 {{preferences[choice.preference]}} · 报告 {{choice.reportId}} · {{choice.targets.join('、')}}</p>
          <p>冻结保存的修订、包、快照与目标。发布不会启动或替换正在运行的实例。</p>
        </template>
      </RuleCommand>
    </template>
  </details>
</template>
<style scoped>
.point-versions{border-block:1px solid var(--line);padding:.75rem 0;margin:.65rem 0;overflow-wrap:anywhere}
.admitted,.not-ready{padding:.75rem;margin:.5rem 0;background:var(--confirmed);color:var(--good)}
.not-ready{background:var(--critical);color:var(--red)}
.admitted p,.not-ready p{margin:.35rem 0}
summary{font-weight:600;cursor:pointer}
.version-head,.difference{display:flex;align-items:center;gap:.5rem;flex-wrap:wrap}
.version-head{justify-content:space-between;margin:.4rem 0}
.version-pair{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,260px),1fr));gap:1rem}
.difference{font-size:.9em;color:var(--amber)}
.version{display:grid;align-content:start;gap:.25rem;border-left:3px solid var(--cyan);padding-left:.65rem;margin:.8rem 0}
.version span:empty{display:none}
button{margin:.4rem .45rem 0 0}
</style>
