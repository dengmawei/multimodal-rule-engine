<script setup>
import PortSummary from '../catalog/PortSummary.vue';
import {computed,ref,watch} from 'vue';
import {configForPage} from '../graph/configuration-wire.js';
import {declaration,selectionLabels} from '../catalog/package-reference.js';

const props=defineProps({
  item:{type:Object,required:true},descriptor:{type:Object,required:true},editable:Boolean,
  references:{type:/** @type {import('vue').PropType<{nodeId:string,ports?:{portId:string,direction:string,description?:string}[]}[]>} */(Array),required:true}
});
const emit=defineEmits(['example']);
const info=computed(()=>declaration(props.descriptor,props.item.packageDigest));
const example=ref(''),error=ref('');
function reset(){
  example.value=JSON.stringify(info.value.example,null,2);
  error.value='';
}
watch(info,reset,{immediate:true});
function tryExample(){
  try{
    const config=configForPage(example.value);
    error.value='';emit('example',config);
  }catch{error.value='请填写完整的 JSON 对象，避免重复字段或精度丢失。';}
}
const compatibility=computed(()=>props.descriptor.compatibility);
const directions={INPUT:'输入',OUTPUT:'输出'};
// 动态端口随节点配置变化。仅展示同摘要、同代次的当前分析，不合并不同节点的端口。
const sources=computed(()=>{
  const resolved=props.references.filter(row=>row.ports);
  return resolved.length?resolved:(info.value.ports?[{ports:info.value.ports,nodeId:''}]:[]);
});
</script>

<template>
  <section class="declaration" aria-label="包声明">
    <div class="version-line">
      <strong>v{{item.packageVersion}}</strong>
      <span v-if="item.selection" class="count">{{selectionLabels[item.selection]}}</span>
      <span>目录代次 {{item.catalogGeneration}}</span>
    </div>
    <p v-if="info.description">{{info.description}}</p>
    <p v-if="info.condition" class="muted">适用条件　{{info.condition}}</p>
    <template v-for="source in sources" :key="source.nodeId">
      <small v-if="source.nodeId">草稿节点 {{source.nodeId}} 的当前解析</small>
      <div class="port-map">
        <div v-for="(label,direction) in directions" :key="direction">
          <strong>{{label}}端口</strong>
          <template v-for="port in source.ports" :key="port.portId">
            <PortSummary v-if="port.direction===direction" :port="port"/>
          </template>
          <p v-if="!source.ports.some(port=>port.direction===direction)" class="muted">无</p>
        </div>
      </div>
    </template>
    <p v-if="!sources.length" class="small muted">包内未提供静态端口说明。连线以画布解析的端口为准。</p>
    <p v-if="info.warning" class="notice">{{info.warning}}</p>
    <div class="actions">
      <details>
        <summary>精确包引用与宿主要求</summary>
        <p class="mono">{{item.packageId}} · {{item.operatorType}}</p>
        <p>摘要 <code>{{item.packageDigest}}</code></p>
        <p>安装记录 {{item.operationId}}</p>
        <p>前端桥接 {{compatibility.frontendBridgeMajor}}
          <template v-if="compatibility.backendSdkMajor"> · SDK {{compatibility.backendSdkMajor}}</template>
          <template v-if="compatibility.javaRelease"> · Java {{compatibility.javaRelease}}</template>
          {{compatibility.contractProfile}}
        </p>
        <p v-if="descriptor.requiredCapabilities?.length">所需能力 {{descriptor.requiredCapabilities.join('、')}}</p>
      </details>
      <details v-if="info.example">
        <summary>查看配置示例</summary>
        <textarea v-model="example" :readonly="!editable" maxlength="65536" aria-label="配置示例 JSON" spellcheck="false"
          :rows="Math.min(9,example.split('\n').length)" class="mono"></textarea>
        <div v-if="editable" class="actions">
          <button class="secondary" @click="tryExample">用示例替换预览配置</button>
          <button class="text-button" @click="reset">还原示例</button>
        </div>
        <small>仅影响本页预览，草稿中的节点保持不变。请核对当前空间的资源授权。</small>
        <p v-if="error" class="error" role="alert">{{error}}</p>
      </details>
    </div>
  </section>
</template>

<style scoped>
.declaration{overflow-wrap:anywhere}
.version-line{display:flex;flex-wrap:wrap;gap:6px 16px;align-items:center;font-size:13px;color:var(--muted);margin-bottom:14px}
.version-line strong,.port-map code{color:var(--cyan)}
.port-map{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));background:var(--base);border:1px solid var(--line);border-radius:5px}
.port-map>div{padding:10px 14px}
.port-map>div+div{border-left:1px solid var(--line)}
.port-map strong{font-size:12px;color:var(--muted)}
.port-map p{margin:4px 0 0}
.port-map>div+div code{color:var(--violet)}
details{margin:8px 0;min-width:0;font-size:13px}
details[open]{flex-basis:100%}
textarea{display:block;width:100%;margin:8px 0;resize:vertical}
.actions{gap:0 24px}
@media(max-width:510px){.port-map>div{padding:9px}.actions{gap:0 12px}}
</style>
