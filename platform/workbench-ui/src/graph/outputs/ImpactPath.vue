<script setup>
import {impacts,phases} from './point-dependencies.js';
/** @typedef {{assetId:string,businessPointId:string}} Point */
/** @typedef {{from:Point,to:Point,kind:string,role:string,phase:string,nodeId:string,field:string,
 * graphId:string,graphRevision:string,bindingRevision:string}} Edge */
defineProps({edges:{type:/** @type {import('vue').PropType<Edge[]>} */(Array),required:true},graph:String});
defineEmits(['locate']);
</script>

<template>
  <ol class="impact-path">
    <li v-for="(edge,i) in edges" :key="i">
      <span>{{edge.from.assetId}}<b>{{edge.from.businessPointId}}</b></span>
      <div>
        <small>{{impacts[edge.kind]}} · {{edge.role}}　{{phases[edge.phase]}}</small>
        <button v-if="edge.graphId===graph && edge.phase==='CANDIDATE'" class="text-button"
          @click="$emit('locate',edge.nodeId)">定位 {{edge.nodeId}} / {{edge.field}}</button>
        <span v-else>{{edge.nodeId}} / {{edge.field}}</span>
        <small>{{edge.graphId}} R{{edge.graphRevision}} · 绑定 R{{edge.bindingRevision}}</small>
      </div>
      <span>{{edge.to.assetId}}<b>{{edge.to.businessPointId}}</b></span>
    </li>
  </ol>
</template>

<style scoped>
.impact-path{list-style:none;margin:.5rem 0;padding:0;container-type:inline-size;max-height:22rem;overflow:auto}
li{display:grid;grid-template-columns:1fr 1.65fr 1fr;align-items:center;gap:12px;border-top:1px solid var(--line);
  overflow-wrap:anywhere;padding:10px 0}
b,small{display:block}
small{color:var(--muted)}
li>div{display:grid;justify-items:center;text-align:center;background:var(--raised);padding:6px 12px;position:relative}
li>div::after{content:'→';color:var(--cyan);position:absolute;right:-9px;top:calc(50% - 15px);font-size:20px}
@container(max-width:510px){
  li{grid-template-columns:1fr;gap:6px}
  li>div{justify-items:start;text-align:left;border-left:2px solid var(--cyan)}
  li>div::after{content:'↓';left:6px;top:auto;bottom:-16px;right:auto}
  li>span:last-child{padding-left:24px}
  b{display:inline;margin-left:8px}
}
</style>
