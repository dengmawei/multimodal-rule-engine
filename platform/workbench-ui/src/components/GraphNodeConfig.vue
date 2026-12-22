<script setup>
import {onBeforeUnmount,ref,shallowRef} from 'vue';
import {PreviewLifecycle} from '../preview/preview-lifecycle.js';
import {canonicalWireValue} from '../preview/wire-values.js';
import {configForPage} from '../graph/configuration-wire.js';
import {checkDescriptor} from '../catalog/package-reference.js';
import OperatorForm from './OperatorForm.vue';

const props=defineProps({references:Array,sources:Array,api:{type:Object,required:true},space:{type:String,required:true},pluginOrigin:{type:String,required:true}});
const emit=defineEmits(['apply']);
const state=shallowRef(null),binding=shallowRef(null),pane=ref(null),bridge=ref(''),error=ref('');
const applying=ref(false);
let intent=0;
const lifecycle=new PreviewLifecycle({api:props.api,spaceId:props.space,onChange:value=>state.value=value,
  onInvalidate:()=>{pane.value?.dispose();bridge.value='';}});
const timer=setInterval(()=>{if(binding.value||state.value?.closures.some(row=>row.phase!=='CLOSED'))void lifecycle.refresh();},3000);

async function open(target,item){
  const ticket=++intent;
  applying.value=false;binding.value=target;error.value='';state.value=null;
  try{
    await lifecycle.close();
    if(ticket!==intent)return;
    const baseline=configForPage(target.configJson);
    const descriptor=checkDescriptor(item,await props.api.descriptor(props.space,target.packageDigest));
    if(ticket===intent)await lifecycle.open(item,descriptor,{initialDraft:baseline});
  }catch(cause){if(ticket===intent)error.value=cause.code??cause.message;}
}
function close(){
  ++intent;binding.value=null;
  void lifecycle.close();
}
function stage(config){
  try{lifecycle.stage(config);}catch(cause){error.value=cause.message;}
}
function activeSession(){
  const session=state.value?.session;
  if(!session||state.value.phase!=='READY'||BigInt(session.deadlineMillis)<=BigInt(Date.now()))throw new Error('SESSION_NOT_ACTIVE');
  return session;
}
function validate(snapshot,options){
  return props.api.validateConfiguration(activeSession(),snapshot,options);
}
async function apply(){
  if(applying.value)return;
  const target=binding.value;
  applying.value=true;error.value='';
  try{
    // 必须复核页面会话与原画布节点。切节点或关闭时，迟到读取不应用到草稿。
    const session=activeSession();
    const snapshot=await pane.value?.readConfig();
    if(!snapshot||target!==binding.value||session?.sessionId!==state.value?.session?.sessionId||state.value.session.readOnly)return;
    activeSession();
    emit('apply',target,canonicalWireValue(snapshot.config),pane.value.chosenFields());
    close();
  }catch(cause){if(target===binding.value)error.value=cause.message;}finally{if(target===binding.value)applying.value=false;}
}
onBeforeUnmount(()=>{clearInterval(timer);close();});
defineExpose({open,close});
</script>

<template>
  <section v-if="binding" class="graph-config-dialog" aria-label="节点配置" role="dialog" aria-modal="true">
    <div class="graph-config-inner">
      <div class="section-heading"><h2>{{state?.item?.displayName||binding.operatorType}}</h2><button class="secondary" @click="close">关闭配置</button></div>
      <p class="muted">应用后更新当前节点。记得保存规则草稿。</p>
      <p v-if="error==='CONFIG_EXACT_JSON_REQUIRED'" class="error" role="alert">配置含有页面无法无损读取的数值，请使用节点的 JSON 编辑。</p>
      <p v-else-if="error==='CONFIG_DUPLICATE_FIELD'" class="error" role="alert">配置含有重复字段，请先修复节点 JSON。</p>
      <p v-else-if="error||state?.error" class="error" role="alert">{{ error||state?.error }}</p>
      <OperatorForm :api="api" :sources="sources" :references="references" in-graph v-if="state?.phase==='READY'&&state.session" :key="state.session.sessionId" ref="pane"
        :session="state.session" :descriptor="state.descriptor" :baseline="state.draft" :plugin-origin="pluginOrigin"
        :validate="validate" @change="stage" @status="bridge=$event" @diagnostic="error=$event" @reload="lifecycle.reload()" />
      <p v-else-if="state?.phase==='UNKNOWN'"><button class="secondary" @click="lifecycle.resolveUnknown({prepare:true,retryCreate:true})">接续配置预览</button></p>
      <button v-else-if="state?.phase==='CLOSED'||state?.phase==='FAILED'" class="secondary" @click="lifecycle.reload()">重新加载配置</button>
      <p v-else-if="!error" class="muted">正在加载随包页面…</p>
      <div class="graph-config-actions"><button class="primary" :disabled="applying||bridge!=='ACTIVE'||state?.phase!=='READY'||state?.session?.readOnly" @click="apply">{{applying?'正在校验…':'应用到节点'}}</button></div>
    </div>
  </section>
</template>
