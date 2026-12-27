<script setup>
import {computed,ref,shallowRef} from 'vue';
import WindowPanel from './WindowPanel.vue';
import {resolveWindow,windowChanges} from './scenario-window.js';
import {localExample} from './local-example.js';
import {weighted} from './window-config.js';

const props=defineProps({panel:{type:Object,required:true}});
const view=computed(()=>{
  const {scope,graph,analysis,scenario}=props.panel;
  const empty={summary:null,binding:null,error:'',field:'',nodeId:'window'};
  try{return {...empty,...resolveWindow({scope,graph,analysis,scenario})};}
  catch{return {...empty,error:'窗口参数无法无损读取，请核对节点原文。'};}
});
const scripts=shallowRef([]);
const error=ref('');
const dialog=ref(null);
let selection=0;
async function readFiles(event){
  const files=Array.from(event.target.files);
  const ticket=++selection;
  const binding=view.value.binding;
  error.value='';
  scripts.value=[];
  try{
    if(!files.length||files.length>2||files.some(file=>file.size>65536))throw new Error();
    const examples=await Promise.all(files.map(async file=>localExample(await file.text(),binding)));
    if(new Set(examples.map(s=>s.version)).size!==examples.length)throw new Error();
    if(ticket===selection&&binding===view.value.binding)scripts.value=examples;
  }catch{
    if(ticket===selection)error.value='请选择一至两份不同的 v2 双泵温度样本，每份不超过 64 KiB。';
  }
}
function apply(delta){
  const {summary}=view.value;
  if(props.panel.writable&&view.value.binding){
    dialog.value.close();
    props.panel.applyBatch(windowChanges(summary,{...summary.form,...delta}));
  }
}
</script>
<template>
  <section aria-label="同窗配置" class="same-window">
    <template v-if="view.error">
      <p role="alert">{{view.error}} {{view.field}}</p>
      <button type="button" @click="panel.locate({nodeId:view.nodeId,focusPort:'in'})">定位 {{view.nodeId}} 输入</button>
    </template>
    <template v-else-if="view.binding">
      <p>编辑 {{panel.scope.editSequence}} · {{panel.scenario.clocks.window}} · PARTIAL，仅预检</p>
      <p>{{view.summary.form.method===weighted?'按时长加权':'按样本平均'}} ·
        {{view.summary.form.windowMillis}} 毫秒 · 应到 {{view.binding.inputs.length}} 台</p>
      <button type="button" @click="dialog.showModal()">配置窗口与同窗关联</button>
      <dialog ref="dialog" aria-label="窗口统计与关联参数">
        <header>
          <strong>窗口统计与同窗关联 · 编辑 {{panel.scope.editSequence}} · 仅预检</strong>
          <button type="button" @click="dialog.close()">返回画布</button>
        </header>
        <p>时间加权沿用每条读数的原有效截止。实际时效由来源提供。</p>
        <label>本地口径样本（仅浏览器内对照）
          <input type="file" multiple accept=".json" @change="readFiles">
        </label>
        <p v-if="error" role="alert">{{error}}</p>
        <WindowPanel :base="panel.base" :model="view.summary" :binding="view.binding"
          :examples="scripts" :writable="panel.writable" :apply="apply"/>
      </dialog>
    </template>
    <p v-else-if="view.summary">
      草稿 R{{panel.base.revision}} · {{view.summary.form.method===weighted?'按时长加权':'按样本平均'}}
      · {{view.summary.form.windowMillis}} 毫秒。当前修订未取得联合预检，暂不可编辑。
    </p>
  </section>
</template>
<style scoped>
.same-window{padding-block:10px;border-block:1px solid var(--line);overflow-wrap:anywhere}
dialog{box-sizing:border-box;max-width:calc(100vw - 24px);width:980px;max-height:92dvh;overflow:auto;
  color:var(--ink);background:var(--surface);border:1px solid var(--line);border-radius:8px;padding:0 16px 16px}
dialog::backdrop{background:#08172e99}
header{display:flex;gap:8px;align-items:center;justify-content:space-between;position:sticky;
  top:0;z-index:1;padding-block:10px;background:var(--surface)}
header button{flex-shrink:0}
p{margin:0 0 6px}
[role=alert]{color:var(--amber)}
input{display:block;width:100%;margin:6px 0 12px}
</style>
