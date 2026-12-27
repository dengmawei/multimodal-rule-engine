<script setup>
import {period,seconds} from './window-evidence.js';
defineProps({context:{type:Object,required:true},title:String});
</script>
<template>
  <header class="object-revision">
    <div>
      <h2>{{context.objectId}} · {{title}}</h2>
      <div class="muted">{{context.graph.graphId}} · 修订 {{context.graph.graphRevision}}　
        窗口 {{period(context)}}　事件 {{context.eventId}}　观察于第 {{seconds(context.observedAtMillis)}}</div>
    </div>
    <slot/>
  </header>
</template>
<style scoped>
.object-revision{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;overflow-wrap:anywhere}
h2{font-size:22px;margin:0 0 2px}
.muted{font-size:13px;font-variant-numeric:tabular-nums}
</style>
