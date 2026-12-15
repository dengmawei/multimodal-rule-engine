<script setup>
import {ref,onMounted,onBeforeUnmount,watch} from 'vue';
import {configurePluginFrame,listenToPluginFrame,installHostFramePolicy} from '../preview/frame-policy.js';
import {PreviewBridge} from '../preview/preview-bridge.js';
const props=defineProps({session:{type:Object,required:true},descriptor:{type:Object,required:true},baseline:{type:Object,required:true},pluginOrigin:{type:String,required:true},validate:{type:Function,required:true}});
const emit=defineEmits(['change','status','diagnostic','reload']);
const phase=ref('WAIT_READY'),container=ref(null);let bridge,stop,frame,loads=0,reloading=false;
function requestReload(){if(!reloading){reloading=true;emit('reload');}}
onMounted(()=>{
  try {
    installHostFramePolicy(document,props.pluginOrigin);
    frame=document.createElement('iframe');frame.title='算子配置页面';frame.className='plugin-frame';
    configurePluginFrame(frame,{managementOrigin:location.origin,pluginOrigin:props.pluginOrigin,resourceUrl:props.session.resourceBase+props.descriptor.frontend.entry});
    bridge=new PreviewBridge({binding:{sessionId:props.session.sessionId,pageInstanceId:props.session.pageInstanceId,nodeId:props.session.nodeId,
      packageDigest:props.session.packageDigest,spaceId:props.session.spaceId},initialConfig:props.baseline,readOnly:props.session.readOnly,
      requestedCapabilities:props.descriptor.frontend.requestedCapabilities,supportedCapabilities:['config.validate'],validate:props.validate,
      send:message=>frame.contentWindow?.postMessage(message,props.pluginOrigin),
      onChange:snapshot=>emit('change',snapshot.config),onState:state=>{phase.value=state;emit('status',state);},
      onDiagnostic:code=>{emit('diagnostic',code);if(code==='PAGE_RELOADED')requestReload();}});
    stop=listenToPluginFrame(window,frame,props.pluginOrigin,event=>bridge.receive(event.data));
    frame.addEventListener('load',()=>{if(++loads>1)requestReload();});
    container.value.append(frame);
  }catch(error){emit('diagnostic',error.message);emit('status','ERROR');}
});
watch(()=>props.session.readOnly,value=>bridge?.setReadOnly(value));
function dispose(){stop?.();try{bridge?.dispose();}finally{frame?.remove();}}
onBeforeUnmount(dispose);
async function readConfig(){if(!bridge)throw new Error('BRIDGE_NOT_ACTIVE');return bridge.getConfig();}
defineExpose({readConfig,dispose});
</script>
<template>
  <p v-if="phase==='WAIT_READY'||phase==='WAIT_ACK'" role="status">正在连接算子自定义页面，初始化后即可操作…</p>
  <p v-if="phase==='ERROR'" class="notice">页面未能完成连接，请核对插件资源服务。
    <button class="secondary" @click="requestReload">重新加载页面</button></p>
  <div ref="container" class="frame-container"></div>
</template>
