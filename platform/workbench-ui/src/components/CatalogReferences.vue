<script setup>
import {computed,ref} from 'vue';
/** @typedef {{nodeId:string,operatorType:string,packageDigest:string,catalogGeneration:string,
 * packageId?:string,packageVersion?:string,displayName?:string,reason?:string,detail?:string,
 * validationAttempt?:string,ports?:{portId:string,direction:string}[]}} Reference */
const props=defineProps({
  rows:{type:/** @type {import('vue').PropType<Reference[]>} */(Array),required:true},
  title:String
});
defineEmits(['locate']);
const term=ref('');
const visible=computed(()=>props.rows.filter(row=>[
  row.nodeId,row.packageId,row.packageVersion,row.packageDigest,row.operatorType,row.displayName
].join(' ').toLowerCase().includes(term.value.trim().toLowerCase())));
</script>

<template>
  <section class="references" aria-label="草稿引用清单">
    <div class="section-heading">
      <h2>草稿引用 · {{title}}</h2>
      <input type="search" aria-label="查找草稿引用" placeholder="节点、版本或摘要" v-model="term">
    </div>
    <p class="muted">当前草稿共 {{rows.length}} 个节点。切换推荐版不会替换已有引用。</p>
    <p v-if="!visible.length">没有匹配的引用，请调整搜索条件。</p>
    <article v-for="row in visible" :key="row.nodeId" :data-node-id="row.nodeId">
      <div class="section-heading">
        <strong>{{row.displayName||row.operatorType}} {{row.packageVersion?'v'+row.packageVersion:'版本待核对'}}</strong>
        <button class="secondary" @click="$emit('locate',row.nodeId)">定位节点</button>
      </div>
      <p v-if="row.reason" class="notice">{{row.reason}}，保留原引用。{{row.detail}}</p>
      <p v-else class="verified">与当前目录一致</p>
      <p>节点 <code>{{row.nodeId}}</code></p>
      <p class="small">{{row.packageId}} · {{row.operatorType}} · 目录代次 {{row.catalogGeneration}}
        <template v-if="row.validationAttempt"> · 验证尝试 {{row.validationAttempt}}</template>
      </p>
      <p class="small mono">{{row.packageDigest}}</p>
      <div v-if="row.ports?.length" class="actions">
        <span v-for="port in row.ports" :key="port.portId">{{port.direction==='INPUT'?'输入':'输出'}} <code>{{port.portId}}</code></span>
      </div>
    </article>
  </section>
</template>

<style scoped>
.references{padding:clamp(15px,2vw,24px);overflow-wrap:anywhere}
article{border-top:1px solid var(--line);padding:14px 0}
article p,.section-heading{margin:0 0 6px}
article .small,.actions{color:var(--muted)}
article .verified,article code{color:var(--cyan)}
</style>
