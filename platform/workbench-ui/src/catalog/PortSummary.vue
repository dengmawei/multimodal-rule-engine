<script setup>
import {kindLabel} from '../graph/port-contract.js';
defineProps({port:{type:Object,required:true}});
</script>
<template>
  <div class="port-summary">
    <code>{{port.portId}}</code> {{port.description}} {{kindLabel(port)}}
    <template v-if="port.guidance">
      <small>{{port.direction==='INPUT'?'输入':'输出'}} · 连接 {{port.guidance.min}}–{{port.guidance.max}} 条
        <template v-if="port.guidance.inheritedInputPort"> · 继承 {{port.guidance.inheritedInputPort}}</template>
      </small>
    </template>
    <small v-for="(field,i) in port.fields??port.guidance?.requirements" :key="i">
      {{field.kind}} {{field.path}} · {{field.type}} {{field.unit}} {{field.nullable?'可空':''}}
    </small>
  </div>
</template>
<style scoped>
.port-summary{margin:6px 0;font-size:13px;overflow-wrap:anywhere}
code{color:var(--cyan)}
small{display:block;color:var(--muted);font-size:12px}
</style>
