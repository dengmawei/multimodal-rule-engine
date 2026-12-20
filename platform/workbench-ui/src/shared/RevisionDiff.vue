<script setup>
import {displayValue} from './interaction.js';
defineProps({
  before:{type:String, required:true},
  after:{type:String, required:true},
  changes:{type:/** @type {import('vue').PropType<{label:string,before?:unknown,after?:unknown}[]>} */ (Array), required:true}
});
</script>
<template>
  <table>
    <caption>修订差异</caption>
    <thead><tr><th>变更项</th><th>原修订 {{before}}</th><th>候选 {{after}}</th></tr></thead>
    <tbody>
      <tr v-for="(change,index) in changes" :key="index">
        <th scope="row">{{change.label}}</th>
        <td>{{displayValue(change.before)}}</td>
        <td>{{displayValue(change.after)}}</td>
      </tr>
      <tr v-if="!changes.length"><td colspan="3">未提供差异项</td></tr>
    </tbody>
  </table>
</template>
<style scoped>
table{table-layout:fixed;width:100%;border-collapse:collapse;overflow-wrap:anywhere}
caption{text-align:left;font-weight:700;font-size:16px;margin-bottom:8px}
th,td{text-align:left;vertical-align:top;padding:8px 6px;border-bottom:1px solid var(--line)}
thead{color:var(--muted);background:var(--raised)}
td:last-child{color:var(--cyan)}
</style>
