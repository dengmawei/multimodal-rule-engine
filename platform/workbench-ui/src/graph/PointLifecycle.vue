<script>
// 换图只丢弃未提交的确认。共享同一空间会话时，重开原图仍能查证未决请求。
const bySession=new WeakMap();
</script>
<script setup>
import {computed,nextTick,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import TransferReport from '../run/TransferReport.vue';
import {RunApi,label,transfers,transferable,intentFor} from '../run/diagnostics.js';
import {createCommand} from '../shared/command.js';
import CommandConfirmation from '../shared/CommandConfirmation.vue';
import {readFailure} from '../shared/interaction.js';

const props=defineProps({api:Object,draft:Object,active:Boolean,fingerprint:String,dirty:Boolean,
  pointReady:{type:Boolean,default:true}});
const {signal,navigate}=useWorkspace();
const api=new RunApi(props.api.client,props.api.space);
const graph=props.draft.graphId;
if(!bySession.has(signal))bySession.set(signal,new Map());
const requests=bySession.get(signal);
const data=shallowRef(null),pending=shallowRef(requests.get(graph)??null),panel=ref(null);
const loading=ref(false),notice=ref('');
let sequence=0;
const same=computed(()=>data.value?.published?.graphRevision===props.draft.revision&&
  data.value?.published?.planFingerprint===props.fingerprint);
const publishable=computed(()=>props.pointReady&&props.fingerprint&&!props.dirty&&!same.value);
const startable=computed(()=>data.value?.published&&['IDLE','STOPPED'].includes(data.value.instance));
const terminal=computed(()=>['CONFIRMED','REJECTED'].includes(pending.value?.command.state.phase));
const canSubmit=computed(()=>props.active&&data.value&&!loading.value&&pending.value&&
  data.value.controlRevision===pending.value.intent.controlRevision&&
  (pending.value.intent.action==='PUBLISH'?publishable.value&&pending.value.intent.graphRevision===props.draft.revision&&
    pending.value.intent.planFingerprint===props.fingerprint:pending.value.destination?
      transferable(data.value,pending.value.intent.action):startable.value));

async function refresh(){
  if(!props.active||signal.aborted)return;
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
function clear(){
  pending.value?.command.dispose();
  requests.delete(graph);
  pending.value=null;
}
function prepare(action){
  if(!data.value||pending.value||!props.active||loading.value)return;
  const publish=action==='PUBLISH';
  const transfer=Object.hasOwn(transfers,action);
  if(transfer?!transferable(data.value,action):publish?!publishable.value:!startable.value)return;
  const version=data.value.published;
  const intent=transfer?intentFor({...data.value,runScope:data.value.operationId,version:data.value.run.version},
    action,crypto.randomUUID()):Object.freeze({action,graphId:graph,requestId:crypto.randomUUID(),
    graphRevision:publish?props.draft.revision:version.graphRevision,
    planFingerprint:publish?props.fingerprint:version.planFingerprint,controlRevision:data.value.controlRevision});
  const destination=data.value[action]?.to;
  const command=createCommand({requestId:intent.requestId,signal,timeoutMs:85000,
    submit:()=>canSubmit.value?api.command(intent,false,destination):null,verify:()=>api.command(intent,true,destination)});
  pending.value={intent,command,version:publish?null:version,destination};
  requests.set(graph,pending.value);
}
watch(terminal,done=>{if(done)refresh();});
watch(()=>[props.active,props.draft.revision],()=>{
  ++sequence;
  loading.value=false;
  data.value=null;
  if(pending.value?.command.state.phase==='READY')clear();
  if(props.active&&panel.value?.open)refresh();
});
onBeforeUnmount(()=>{
  sequence++;
  if(pending.value?.command.state.phase==='READY'||terminal.value)clear();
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
    <template v-if="data">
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
      <TransferReport :row="data"/>
      <template v-if="!pending">
        <template v-for="(name,action) in transfers" :key="action">
          <button class="primary" v-if="transferable(data,action)" :disabled="loading" @click="prepare(action)">{{name}}</button>
        </template>
        <button v-if="publishable" class="secondary" :disabled="loading" @click="prepare('PUBLISH')">发布此修订</button>
        <button v-if="startable" class="primary" :disabled="loading" @click="prepare('START')">启动已发布版</button>
        <button v-if="data.run" class="secondary" @click="navigate('run',{operation:data.operationId??data.run.id,group:data.run.groupId})">查看进度与运维操作</button>
      </template>
    </template>
    <template v-if="pending">
      <CommandConfirmation :command="pending.command" :allow-submit="!!canSubmit" :allow-verify="active"
        :title="pending.destination?'核对并'+transfers[pending.intent.action]:pending.version?'核对并启动':'核对并发布'" @cancel="clear">
        <p v-if="pending.destination">{{pending.intent.version}} → {{pending.destination}} · 持有代次 {{pending.intent.ownerEpoch}}。
          按生效时的最新提交接续，保留旧交付责任，不补发历史结果。即使没有输出也继承已提交的成员状态。</p>
        <p v-else-if="pending.version">启动 {{pending.version.version}}，按快照 R{{pending.version.snapshotRevision}}
          消费正式来源。{{pending.version.members.join('、')}} → {{pending.version.targets.join('、')}}</p>
        <p v-else>冻结保存的修订、包、快照与目标。发布不会启动或替换正在运行的实例。</p>
        <p v-if="pending.destination">规则 {{graph}} · 控制修订 {{pending.intent.controlRevision}} · {{pending.intent.operationId}}</p>
        <p v-else>规则 {{graph}} · 修订 R{{pending.intent.graphRevision}}</p>
        <code>{{pending.intent.planFingerprint}}</code>
      </CommandConfirmation>
      <button v-if="pending.command.state.phase==='READY'" @click="clear">取消操作</button>
      <button v-if="terminal" @click="clear">结束核对</button>
    </template>
  </details>
</template>
<style scoped>
.point-versions{border-block:1px solid var(--line);padding:.75rem 0;margin:.65rem 0;overflow-wrap:anywhere}
summary{font-weight:600;cursor:pointer}
.version-head,.difference{display:flex;align-items:center;gap:.5rem;flex-wrap:wrap}
.version-head{justify-content:space-between;margin:.4rem 0}
.version-pair{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,260px),1fr));gap:1rem}
.difference{font-size:.9em;color:var(--amber)}
.version{display:grid;align-content:start;gap:.25rem;border-left:3px solid var(--cyan);padding-left:.65rem;margin:.8rem 0}
.version span:empty{display:none}
button{margin:.4rem .45rem 0 0}
</style>
