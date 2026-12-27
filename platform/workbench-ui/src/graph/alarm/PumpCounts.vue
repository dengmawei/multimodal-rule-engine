<script setup>
import {computed, ref, watch} from 'vue';
import {pumpEvents} from './samples.js';
import {countPumps} from './study.js';

const props = defineProps({settings:Object});
const replayed = ref(false);
watch(() => [props.settings.scope,props.settings.identity,props.settings.distinct], () => { replayed.value = false; });
const result = computed(() => countPumps(props.settings, replayed.value ? [...pumpEvents,...pumpEvents] : pumpEvents));
function clock(seconds) {
  const minute = String(Math.floor(seconds / 60) % 60).padStart(2,'0');
  const second = String(seconds % 60).padStart(2,'0');
  return (10 + Math.floor(seconds / 3600)) + ':' + minute + ':' + second;
}
</script>

<template>
  <div class="replay">
    <strong>按生效时刻分窗 · 含起点，不含终点</strong>
    <button class="secondary" @click="replayed=!replayed">{{replayed?'还原原始输入':'整批重放一次'}}</button>
  </div>
  <div class="plot" role="status">
    <table aria-label="跨小时事件统计">
      <thead><tr>
        <th>样本时段</th><th>输入</th><th>唯一事件</th><th>触发次数</th><th>恢复次数</th>
        <th>{{settings.distinct==='device'?'触发设备数':'触发机组数'}}</th><th>期末开启</th>
      </tr></thead>
      <tbody>
        <tr v-for="w in result.windows" :key="w.start+'-'+w.end">
          <td>{{clock(w.start).slice(0,5)}} – {{clock(w.end).slice(0,5)}}</td>
          <td>{{w.received}}</td><td>{{w.unique}}</td><td>{{w.triggered}}</td><td>{{w.recovered}}</td>
          <td>{{w.objects.length}} <small>{{w.objects.join('、')}}</small></td>
          <td>{{w.active.length}} <small>{{w.active.join('、')}}</small></td>
        </tr>
      </tbody>
    </table>
  </div>
  <p>期初{{result.initial.length?' A0 已开启':'无开启告警'}}。期末取自完整样本的状态回放。两小时内按对象重新去重。</p>
  <details>
    <summary>核对事件与重发明细</summary>
    <div class="plot">
      <table>
        <thead><tr><th>生效时刻</th><th>泵</th><th>告警</th><th>事件</th><th>动作</th><th>计数处理</th></tr></thead>
        <tbody><tr v-for="(e,i) in result.log" :key="i">
          <td>{{clock(e.at)}}</td><td>{{e.device}}</td><td>{{e.episodeId}}</td><td>{{e.eventId}}</td>
          <td>{{e.transition==='TRIGGERED'?'触发':'恢复'}}</td><td>{{e.duplicate?'重发，跳过':'计入'}}</td>
        </tr></tbody>
      </table>
    </div>
  </details>
</template>

<style scoped>
.replay{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px}
tbody tr:last-child{background:var(--raised)}
small{color:var(--muted)}
</style>
