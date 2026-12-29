<script setup>
import {onBeforeUnmount,ref,shallowRef} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import {createCommand} from '../shared/command.js';
import CommandConfirmation from '../shared/CommandConfirmation.vue';
import {identity} from '../preview/wire-values.js';
import {managedConfirmation} from './managed-runs.js';
import {scenarioError,outputLabel} from './scenario-publication.js';
import {runtimePlan,managedState,startReceipt,channelApproval,readChannel,startChannel} from './scenario-execution.js';

const props=defineProps({api:Object,draft:Object,result:Object});
const {signal,access}=useWorkspace();
const api=props.api;
const view=shallowRef(null),approval=shallowRef(null),command=shallowRef(null);
const busy=ref(false),error=ref(''),detail=ref(''),managed=ref(false),submitted=ref(false);
const original=ref('');
const page=new AbortController();
const active=()=>!signal.aborted&&!page.signal.aborted;
onBeforeUnmount(()=>{
  page.abort();
  command.value?.dispose();
});

// 只保存查证身份。按空间、主体和原运行隔离，刷新后先查询原请求，不能生成新号替代未知决定。
function key(plan,step){
  return JSON.stringify(['gewu.scenario',api.client.base,api.space,access.actorId,plan.graphId,
    plan.graphRevision,plan.rule,plan.operationId,step]);
}
function previous(plan,step){
  const value=sessionStorage.getItem(key(plan,step));
  return value===null?null:identity(value);
}
function remember(plan,step,id){
  if(!active()||previous(plan,step)!==null)throw new Error('REQUEST_ALREADY_SENT');
  sessionStorage.setItem(key(plan,step),identity(id));
}
function clear(){
  command.value?.dispose();
  command.value=null;
}

async function inspect(){
  if(!active()||busy.value||command.value)return;
  busy.value=true;
  error.value=detail.value=original.value='';
  view.value=approval.value=null;
  submitted.value=managed.value=false;
  const read=page.signal;
  try{
    const plan=await runtimePlan(api,props.result,props.draft.editor.scenarioPlan.selection.kind,read);
    if(!active())return;
    const id=previous(plan,'START');
    if(id){
      original.value=id;
      const receipt=await startReceipt(api,plan,id,read);
      if(!active())return;
      if(!receipt.accepted){
        sessionStorage.removeItem(key(plan,'START'));
        detail.value='原受管启动已被拒绝，请重新核对。';
        return;
      }
    }

    const status=await managedState(api,plan,read);
    if(!active())return;
    if(!status?.activeVersion){
      if(id||previous(plan,'CHANNEL'))throw new Error('MANAGED_RESULT_UNKNOWN');
      view.value=plan;
      return;
    }
    managed.value=true;
    const grant=await channelApproval(api,plan,read);
    if(!active())return;
    const dispatched=previous(plan,'CHANNEL');
    if((id&&grant.requestId!==id)||(dispatched&&dispatched!==grant.requestId))throw new Error('REQUEST_MISMATCH');
    original.value=grant.requestId;
    submitted.value=!!dispatched||!grant.canStart;
    approval.value=grant;
    view.value=plan;
  }catch(e){
    if(active())error.value=scenarioError(e)+(original.value?' 请保留原请求号查证，不要重发。':'');
  }finally{busy.value=false;}
}

function outcome(id,accepted,message){
  return {requestId:id,phase:accepted?'CONFIRMED':'REJECTED',message};
}

function prepareManaged(){
  if(!active()||command.value||!view.value||managed.value||busy.value)return;
  const plan=view.value,request=crypto.randomUUID();
  const submit=managedConfirmation(api,{space:api.space,rule:plan.rule,run:plan.operationId,request,
    operation:'START',revision:'0',version:plan.version,fingerprint:plan.compiledFingerprint});
  function settle(receipt){
    if(receipt.unknown)return null;
    if(receipt.blocked||!receipt.accepted){
      if(previous(plan,'START')===request)sessionStorage.removeItem(key(plan,'START'));
      return outcome(request,false,'受管启动已拒绝，请核对运行授权和原计划。');
    }
    return outcome(request,true,'受管启动已确认。请重查通道许可，尚未推进通道。');
  }
  command.value=createCommand({requestId:request,signal,timeoutMs:85000,
    submit:async()=>{
      if(!active()||view.value!==plan||managed.value)return null;
      remember(plan,'START',request);
      original.value=request;
      return settle(await submit(true));
    },
    verify:async()=>settle(await startReceipt(api,plan,request,page.signal))
  });
}

async function lookup(){
  const grant=approval.value;
  if(!grant||!active()||command.value||busy.value)return;
  busy.value=true;
  error.value=detail.value='';
  try{
    detail.value=await readChannel(api,grant,page.signal);
  }catch(e){if(active())error.value=scenarioError(e);}
  finally{busy.value=false;}
}

function prepareChannel(){
  const plan=view.value,grant=approval.value;
  if(!active()||!grant?.canStart||submitted.value||command.value||busy.value)return;
  const request=grant.requestId;
  command.value=createCommand({requestId:request,signal,timeoutMs:85000,
    submit:async()=>{
      // 原 START 号在此仅用于查证。控制端从原运行取回模式、游标与写权，浏览器不传入任何运行参数。
      if(!active()||approval.value!==grant||submitted.value)return null;
      // 确认框停留期间可能已换模式或派发。只读复核不通过时不提交，也不改投另一个入口。
      let fresh;
      try{fresh=await channelApproval(api,plan,page.signal);}
      catch{return outcome(request,false,'未能复核通道权限，本次未提交，请重查。');}
      if(!active()||command.value?.state.phase!=='SUBMITTING'||approval.value!==grant)return null;
      if(!fresh.canStart||fresh.mode!==grant.mode||fresh.requestId!==request)
        return outcome(request,false,'原请求或授权模式已变化，本次未提交，请重查。');
      remember(plan,'CHANNEL',request);
      submitted.value=true;
      return outcome(request,true,await startChannel(api,fresh));
    },
    verify:async()=>outcome(request,true,await readChannel(api,grant,page.signal))
  });
}
function finish(){
  clear();
  void inspect();
}
</script>

<template>
  <section class="execution" aria-label="受管计算与通道">
    <button type="button" class="secondary" :disabled="busy||!!command" @click="inspect">
      {{busy?'核对中…':'核对受管计算与通道'}}
    </button>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-if="original">受管启动原请求号 <code>{{original}}</code></p>
    <p v-if="managed">已有受管计算版本。通道需另行核准。</p>
    <template v-if="view">
      <p>{{view.rule}} · {{view.version}} · {{view.stages.length}} 个阶段 · 原运行 {{view.operationId}}</p>
      <details><summary>核对编译依据</summary>
        <p>正式计划 {{view.planFingerprint}}</p><p>受管编译 {{view.compiledFingerprint}}</p>
        <p>分区 {{view.partitionDigest}}</p>
      </details>
      <button v-if="!managed&&!command" class="secondary" type="button" @click="prepareManaged">准备受管启动</button>
      <template v-if="approval">
        <p>{{approval.mode==='RESIDENT'?'常驻通道':'批准批次'}} · {{submitted?'只查原通道，不重复派发':'可申请首次推进'}}</p>
        <button v-if="!submitted&&!command" class="primary" type="button" @click="prepareChannel">准备通道操作</button>
        <button v-if="submitted&&!command" class="secondary" type="button" :disabled="busy" @click="lookup">只读查询原通道</button>
      </template>
      <template v-if="command">
        <CommandConfirmation :command="command" :allow-submit="active()&&!busy" :allow-verify="active()"
          :title="!approval?'确认受管启动':approval.mode==='RESIDENT'?'确认启动常驻通道':'确认推进批准批次'" @cancel="clear">
          <p>原图 {{view.graphId}} · R{{view.graphRevision}} · {{view.version}} · {{outputLabel(draft)}}</p>
          <p>{{view.rule}} · 原运行 {{view.operationId}}</p>
          <p>{{approval?'将消费正式来源并按原计划处理结果。外部目标可能收到业务数据。':'申请原运行的分区写权。通道仍需独立确认。'}}</p>
        </CommandConfirmation>
        <button v-if="command.state.phase==='READY'" type="button" class="secondary" @click="clear">取消操作</button>
        <button v-if="['CONFIRMED','REJECTED'].includes(command.state.phase)" type="button" class="secondary"
          @click="finish">结束核对并重查</button>
      </template>
    </template>
    <p v-if="detail" role="status">{{detail}}</p>
    <p class="muted">通道状态与计算结果单独记录。实际业务接收请核对目标方原始凭证。</p>
  </section>
</template>

<style scoped>
.execution{margin-top:.75rem;border-top:1px solid var(--line);padding-top:.75rem}
p,details{margin:.5rem 0}
[role=alert]{color:var(--amber)}
</style>
