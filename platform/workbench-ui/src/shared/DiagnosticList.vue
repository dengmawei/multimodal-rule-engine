<script setup>
import {computed} from 'vue';
import {diagnosticGroups} from './interaction.js';

const props = defineProps({rows:{type:Array, required:true}});
const emit = defineEmits(['locate']);
const groups = computed(() => diagnosticGroups(props.rows));
</script>
<template>
  <div v-for="{primary, impacts} in groups" :key="primary.id" class="diagnostic">
    <div class="finding">
      <code>{{primary.code}}</code>
      <span>{{primary.message}}</span>
      <button v-if="primary.target" type="button" class="text-button"
        @click="emit('locate',primary.target)">{{primary.action || '定位'}}</button>
    </div>
    <details v-if="impacts.length">
      <summary>其他影响 · {{impacts.length}} 处</summary>
      <div v-for="row in impacts" :key="row.id" class="finding">
        <code>{{row.code}}</code>
        <span>{{row.message}}</span>
        <button v-if="row.target" type="button" class="text-button"
          @click="emit('locate',row.target)">{{row.action || '定位'}}</button>
      </div>
    </details>
  </div>
</template>
<style scoped>
.diagnostic{border-top:1px solid var(--line);padding:10px 0;overflow-wrap:anywhere}
.finding{display:flex;align-items:center;gap:4px 14px;flex-wrap:wrap}
code{color:var(--amber)}
details{padding-left:16px;margin:4px 0}
</style>
