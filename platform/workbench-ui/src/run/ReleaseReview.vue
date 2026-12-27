<script setup>
import {computed} from 'vue';
import {changes,decisions,preferences,versionFields} from './release-review.js';

const props=defineProps({row:Object,draft:Object,choice:Object,blocked:String,preference:String,locked:Boolean});
const emit=defineEmits(['select']);
function selectPreference(event){
  emit('select',event.target.value);
}
const fields=computed(()=>versionFields(props.row,props.draft,props.choice));
const review=computed(()=>props.choice?.review.data);
</script>

<template>
  <section class="release-review" aria-label="版本差异与准入">
    <header>
      <h3>版本差异与准入</h3>
      <label v-if="row.releaseReview">运行偏好
        <select :value="preference" :disabled="locked" @change="selectPreference">
          <option v-for="(name,key) in preferences" :value="key" :key="key">{{name}}</option>
        </select>
      </label>
    </header>
    <table>
      <thead><tr><th>核对项</th><th>当前运行</th><th>拟发布</th></tr></thead>
      <tbody>
        <tr v-for="field in fields" :key="field.name" :class="{changed:field.changed}">
          <th scope="row">{{field.name}}</th><td>{{field.before}}</td><td>{{field.after}}</td>
        </tr>
      </tbody>
    </table>
    <p v-if="row.releaseReview" class="muted">运行偏好只影响资源分配，触发、时间和交付策略保持不变。</p>
    <p v-else class="muted">当前服务未提供偏好与复核记录，按保存计划检查。发布后仍需单独启动或切换。</p>
    <template v-if="review">
      <p><strong>{{decisions[review.decision]}}</strong> · {{review.changes.map(key=>changes[key]).join('、')}}</p>
      <p>{{review.reason}}</p>
      <p v-if="choice.reportId">本次报告 {{choice.reportId}} · 资源快照 {{review.candidate.resourceSnapshotId}}</p>
      <p v-if="review.target">绑定 R{{review.target.bindingRevision}} · 映射{{review.target.mappingValid?'有效':'无效'}}
        · {{review.target.writeAllowed?'有写权':'无写权'}} · 路径{{review.target.pathChecked?'已核对':'未核对'}}
        · 能力{{review.target.capable?'满足':'不足'}}</p>
    </template>
    <p v-if="blocked" class="blocked" role="status">{{blocked}}</p>
  </section>
</template>

<style scoped>
.release-review{margin-block:1rem;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:.4rem}
h3,p{margin:.35rem 0}
select{margin-left:.4rem;width:auto}
table{width:100%;table-layout:fixed;border-collapse:collapse;text-align:left;margin:.45rem 0}
th,td{padding:.4rem .56rem;border-bottom:1px solid var(--line);vertical-align:top}
th:first-child{width:26%}
thead{color:var(--muted);background:var(--raised)}
.changed td:last-child{color:var(--cyan);background:var(--tint);font-weight:600}
.blocked{color:var(--amber)}
</style>
