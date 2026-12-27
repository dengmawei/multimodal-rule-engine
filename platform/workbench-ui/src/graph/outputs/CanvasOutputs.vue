<script setup>
import {computed,onMounted,ref,shallowRef} from 'vue';
import {identity} from '../../preview/wire-values.js';
import {mismatch,restriction,verifyReference} from '../../catalog/package-reference.js';
import {readFailure} from '../../shared/interaction.js';
import {draftRevision} from '../form-model.js';
import {fieldReferences,withReferences} from '../graph-editor.js';
import {portDecision} from '../port-contract.js';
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
const denied=ref(false);
const changes=shallowRef(new Map());
const added=shallowRef([]);
const adding=ref(false),addError=ref('');
const staged=computed(()=>changes.value.size>0||added.value.length>0);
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
  loading.value=true;failed.value=false;targets.value=[];addError.value='';
  try{
    targets.value=await props.api.outputTargets();
    const config=initialConfig();
    if(!version.value)version.value=config.ruleVersion??'';
    if(!staged.value&&!objects.value.includes(objectId.value)){
      objectId.value=targets.value.find(t=>t.id===config.target)?.objectId??
        (objects.value.length===1?objects.value[0]:'');
    }
  }catch(error){failed.value=true;denied.value=readFailure(error)==='DENIED';}
  finally{loading.value=false;}
}
onMounted(()=>{dialog.value.showModal();void refresh();});

// 面板暂存多目标修改。只有显式应用才写入画布，所有目标共用一次撤销。
const pending=computed(()=>{
  const nodes=[...draft.graph.nodes,...added.value.map(item=>item.node)];
  const edges=[...draft.graph.edges,...added.value.map(item=>item.edge)];
  const graph={...draft.graph,edges,nodes:nodes.map(n=>{
    const change=changes.value.get(n.nodeId);
    return change?{...n,configJson:change.configJson}:n;
  })};
  let editor=draft.editor;
  if(added.value.length){
    const positions={...editor.positions};
    for(const {node,position} of added.value)positions[node.nodeId]=position;
    editor={...editor,positions};
  }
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
const editable=computed(()=>props.writable&&validVersion.value&&objects.value.includes(objectId.value)&&!loading.value&&
  !failed.value&&context.value.analysisCurrent&&props.state.draft===draft&&base.localRevision===props.state.localRevision);
const review=computed(()=>panel.review(context.value));
const current=computed(()=>review.value.rows.find(row=>row.node.nodeId===selected.value));
const newIds=computed(()=>new Set(added.value.map(item=>item.node.nodeId)));
const inserted=computed(()=>newIds.value.has(selected.value));
const canApply=computed(()=>editable.value&&!adding.value&&changes.value.size>0&&review.value.rows
  .every(row=>{
    const id=row.node.nodeId;
    const item=props.available(row.node);
    if(newIds.value.has(id)&&restriction(item))return false;
    // 允许画布保留尚未接线的空节点，已选目标和本次新增的分支必须逐一通过核对。
    if(!newIds.value.has(id)&&!changes.value.has(id)&&row.node.configJson==='{}')return true;
    return !row.issues.length&&!!item;
  }));

// 同源新增也属于新包引用。沿用画布的目录、清单与端口检查，不继承映射、写权或建点意图。
async function addBinding(){
  const row=current.value;
  if(!editable.value||adding.value||row.issues.length)return;
  addError.value='';
  const {graph,analysis}=context.value;
  const item=props.available(row.node);
  if(restriction(item)){addError.value='当前结果包不可新增引用，请刷新目录。';return;}
  if(graph.nodes.length>=32){addError.value='当前规则已达到 32 个节点上限。';return;}
  const node={...row.node,nodeId:crypto.randomUUID(),configJson:'{}'};
  const from={nodeId:row.source.nodeId,portId:row.source.portId};
  const to={nodeId:node.nodeId,portId:'result'};
  const decision=portDecision({...graph,nodes:[...graph.nodes,node]},analysis,from,to);
  if(decision.error){addError.value=decision.error;return;}

  adding.value=true;
  try{
    await verifyReference(props.api.client,props.api.space,item);
    if(!dialog.value?.open||!editable.value||row!==current.value||analysis!==props.state.analysis||
        mismatch(item,props.available(row.node))){
      addError.value='草稿或目录已变更，请重新核对目标。';
      return;
    }
    const positions=pending.value.editor.positions??{};
    const x=positions[selected.value]?.x??30;
    const position={x,y:Math.max(38,...Object.keys(positions).map(id=>positions[id].y))+186};
    added.value=[...added.value,{node,position,edge:{edgeId:crypto.randomUUID(),from,to}}];
    selected.value=node.nodeId;
  }catch{
    addError.value='无法确认结果包版本与新引用权限，未添加目标。';
  }finally{adding.value=false;}
}
function discardBinding(){
  if(!inserted.value||adding.value)return;
  const next=new Map(changes.value);
  next.delete(selected.value);
  changes.value=next;
  added.value=added.value.filter(item=>item.node.nodeId!==selected.value);
  selected.value=props.selected;
  addError.value='';
}
function stage(change){
  if(!editable.value||adding.value||change.binding.nodeId!==selected.value||!props.available(current.value.node))return;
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
        <select v-model="objectId" :disabled="!writable||loading||staged||adding">
          <option value="" disabled>请选择对象</option>
          <option v-for="id in objects" :key="id">{{id}}</option>
        </select>
      </label>
      <label>规则版本
        <input v-model.trim="version" placeholder="例如 v1" maxlength="128" :disabled="!writable||staged||adding">
      </label>
      <button type="button" :disabled="loading||adding" @click="refresh">刷新目标</button>
      <button v-if="writable" type="button" :disabled="state.analyzing||adding" @click="emit('preview')">重新解析</button>
      <button v-if="writable" type="button" :disabled="adding||!editable||!!current.issues.length" @click="addBinding">
        {{adding?'核对结果包…':'添加同源目标'}}
      </button>
      <button v-if="writable&&inserted" type="button" :disabled="adding" @click="discardBinding">撤回新增</button>
      <button type="button" @click="dialog.close()">取消</button>
      <button v-if="writable" type="button" class="primary" :disabled="!canApply" @click="apply">应用到草稿</button>
    </div>
    <p v-if="loading||state.analyzing" role="status">正在读取授权目标和上游字段…</p>
    <p v-else-if="state.error" role="alert">上游字段解析失败，请重新解析后再应用。</p>
    <p v-else-if="failed" role="alert">授权目标加载失败 · {{selected}}。{{denied?'无权查看当前空间目标，请核对授权后刷新。':'无法确认目标，请刷新重试。'}}</p>
    <p v-else-if="!targets.length" role="status">当前空间暂无授权目标，请联系管理员配置输出目标。</p>
    <p v-else-if="staged&&!objects.includes(objectId)" role="alert">原对象已不在授权范围，请取消暂存或恢复授权后刷新。</p>
    <p v-else-if="writable&&!validVersion" role="status">请填写规则版本，以字母或数字开头，可包含点、冒号、下划线和短横线。</p>
    <p v-else-if="addError" role="alert">{{addError}}</p>
    <component v-if="!loading&&!failed&&targets.length&&(!staged||objects.includes(objectId))"
      :is="panel.component" :context="context" :selected="selected"
      :writable="editable&&!adding&&!!available(current.node)"
      @select="selected=$event;addError=''" @change="stage"/>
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
