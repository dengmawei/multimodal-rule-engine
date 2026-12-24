<script setup>
import {computed,onMounted,ref,shallowRef} from 'vue';
import {identity} from '../../preview/wire-values.js';
import {draftRevision} from '../form-model.js';
import {fieldReferences,withReferences} from '../graph-editor.js';
import {registerResultOutput} from './register.js';

const props=defineProps({
  state:{type:Object,required:true},api:{type:Object,required:true},
  selected:String,writable:Boolean,available:{type:Function,required:true}
});
const emit=defineEmits(['close','apply','preview']);
const dialog=ref(null);
const {draft}=props.state;
const base=draftRevision(props.api.space,props.state);
const selected=ref(props.selected);
const panels=new Map();
registerResultOutput((type,entry)=>panels.set(type,entry));
const panel=panels.get(draft.graph.nodes.find(n=>n.nodeId===selected.value).operatorType);
const targets=shallowRef([]),loading=ref(false),failed=ref(false);
const changes=shallowRef(new Map());
const objectId=ref(''),version=ref('');
const objects=computed(()=>[...new Set(targets.value.map(t=>t.objectId))]);
const validVersion=computed(()=>{
  try{return !!identity(version.value);}catch{return false;}
});

function initialConfig(){
  const nodes=draft.graph.nodes.filter(n=>panels.has(n.operatorType));
  for(const node of [nodes.find(n=>n.nodeId===selected.value),...nodes]){
    try{
      const config=JSON.parse(node.configJson);
      if(config?.target&&typeof config.ruleVersion==='string')return config;
    }catch{ /* 不从无效配置推断目标 */ }
  }
  return {};
}
async function refresh(){
  loading.value=true;failed.value=false;targets.value=[];
  try{
    targets.value=await props.api.outputTargets();
    const config=initialConfig();
    if(!version.value)version.value=config.ruleVersion??'';
    if(!objects.value.includes(objectId.value)){
      objectId.value=targets.value.find(t=>t.id===config.target)?.objectId??
        (objects.value.length===1?objects.value[0]:'');
    }
  }catch{failed.value=true;}
  finally{loading.value=false;}
}
onMounted(()=>{dialog.value.showModal();void refresh();});

// 面板暂存多目标修改。只有显式应用才写入画布，所有目标共用一次撤销。
const pending=computed(()=>{
  const graph={...draft.graph,nodes:draft.graph.nodes.map(n=>{
    const change=changes.value.get(n.nodeId);
    return change?{...n,configJson:change.configJson}:n;
  })};
  let editor=draft.editor;
  for(const node of graph.nodes){
    const change=changes.value.get(node.nodeId);
    if(!change)continue;
    const {sourceNode,sourcePort}=JSON.parse(change.configJson);
    const refs=change.sources.map(({name,path,key})=>({
      parameter:name,fieldId:path,nodeId:sourceNode,portId:sourcePort,toPort:'result',key
    }));
    editor=withReferences({graph,editor},node,refs);
  }
  const intents=new Map(Object.entries(editor.pointIntents??{}));
  for(const [node,change] of changes.value){
    if(change.intent)intents.set(node,change.intent);
    else intents.delete(node);
  }
  if(intents.size||editor.pointIntents)editor={...editor,pointIntents:Object.fromEntries(intents)};
  return {graph,editor};
});
const context=computed(()=>{
  const references=Object.create(null);
  for(const ref of fieldReferences(pending.value)){
    (references[ref.target]??=[]).push({path:ref.fieldId,key:ref.key});
  }
  return {...base,spaceId:base.space,objectId:objectId.value,ruleVersion:version.value,
    graph:pending.value.graph,analysis:props.state.analysis,
    analysisCurrent:props.state.analysisCurrent&&!props.state.analyzing&&!props.state.error,
    targets:targets.value,references,intents:pending.value.editor.pointIntents};
});
const editable=computed(()=>props.writable&&validVersion.value&&!!objectId.value&&!loading.value&&
  !failed.value&&context.value.analysisCurrent);
const canApply=computed(()=>editable.value&&changes.value.size>0&&panel.review(context.value).rows
  .every(row=>!changes.value.has(row.node.nodeId)||(!row.issues.length&&props.available(row.node))));
function stage(change){
  if(!editable.value||change.binding.nodeId!==selected.value)return;
  changes.value=new Map(changes.value).set(selected.value,change);
}
function apply(){
  if(canApply.value)emit('apply',base,pending.value,selected.value);
}
</script>

<template>
  <dialog ref="dialog" class="canvas-output" aria-label="配置结果输出" @close="emit('close')">
    <div class="scope">
      <label>业务对象
        <select v-model="objectId" :disabled="!writable||loading||!!changes.size">
          <option value="" disabled>请选择对象</option>
          <option v-for="id in objects" :key="id">{{id}}</option>
        </select>
      </label>
      <label>规则版本
        <input v-model.trim="version" placeholder="例如 v1" maxlength="128" :disabled="!writable||!!changes.size">
      </label>
      <button type="button" :disabled="loading" @click="refresh">刷新目标</button>
      <button v-if="writable" type="button" :disabled="state.analyzing" @click="emit('preview')">重新解析</button>
      <button type="button" @click="dialog.close()">取消</button>
      <button v-if="writable" type="button" class="primary" :disabled="!canApply" @click="apply">应用到草稿</button>
    </div>
    <p v-if="loading||state.analyzing" role="status">正在读取授权目标和上游字段…</p>
    <p v-else-if="state.error" role="alert">上游字段解析失败，请重新解析后再应用。</p>
    <p v-else-if="failed" role="alert">授权目标加载失败，请核对空间权限后刷新。</p>
    <p v-else-if="!targets.length" role="status">当前空间暂无授权目标，请联系管理员配置输出目标。</p>
    <p v-else-if="writable&&!validVersion" role="status">请填写规则版本，以字母或数字开头，可包含点、冒号、下划线和短横线。</p>
    <component :is="panel.component" :context="context" :selected="selected"
      :writable="editable&&!!available(pending.graph.nodes.find(n=>n.nodeId===selected))"
      @select="selected=$event" @change="stage"/>
  </dialog>
</template>

<style scoped>
.canvas-output{width:min(1120px,96vw);max-height:90vh;padding:0;background:var(--surface);color:var(--ink);
  border:1px solid var(--line);border-radius:12px;margin:auto;overflow:auto}
.canvas-output::backdrop{background:rgb(0 10 20 / 68%)}
.scope{display:flex;flex-wrap:wrap;align-items:end;gap:12px;padding:16px;border-bottom:1px solid var(--line)}
.scope label{display:grid;gap:6px;flex:1;min-width:140px;max-width:100%}
.scope select,.scope input{min-width:0;width:100%}
.canvas-output>p{padding:10px 16px;margin:0;background:var(--warning);color:var(--amber)}
</style>
