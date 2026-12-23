<script setup>
import {computed,ref} from 'vue';
import {loadSample} from './load-sample.js';

const scenario = ref('base');
const options = {base:'原始样本',rating:'P101 额定功率改为 80 kW',transfer:'P102 转入 GB'};
const original = loadSample('base');
const result = computed(() => loadSample(scenario.value));
const percent = n => Number(n.toFixed(2))+'%';
</script>

<template>
  <section aria-label="U01 负载率样例">
    <h3>U01 · 装置负载率</h3>
    <p class="notice">独立设计样本，三台泵取同一时刻的读数。每次调整都从原始样本开始，不关联当前目录或运行快照。</p>
    <div class="actions">
      <button v-for="(label,key) in options" :key="key" :aria-pressed="scenario===key"
        @click="scenario=key">{{label}}</button>
    </div>
    <table>
      <caption>负载率 = 实际轴功率 ÷ 额定轴功率</caption>
      <thead><tr><th>泵</th><th>机组</th><th>实际 kW</th><th>额定 kW</th><th>负载率</th></tr></thead>
      <tbody>
        <tr v-for="(pump,i) in result.pumps" :key="pump.id">
          <th>{{pump.id}}</th>
          <td><del v-if="pump.group!==original.pumps[i].group">{{original.pumps[i].group}}</del> {{pump.group}}</td>
          <td>{{pump.actual}}</td>
          <td><del v-if="pump.rated!==original.pumps[i].rated">{{original.pumps[i].rated}}</del> {{pump.rated}}</td>
          <td>{{percent(pump.percent)}}</td>
        </tr>
      </tbody>
    </table>
    <p class="groups">
      <span v-for="g in result.groups" :key="g.id"><strong>{{g.id}} {{percent(g.percent)}}</strong> · {{g.members.join('、')}}</span>
    </p>
    <dl>
      <div><dt>装置按泵等权</dt><dd>{{percent(result.pumpMean)}}</dd>三台泵各计一次</div>
      <div><dt>机组等权</dt><dd>{{percent(result.groupMean)}}</dd>两个机组均值再平均</div>
      <div><dt>总功率比</dt><dd>{{percent(result.totalRatio)}}</dd>实际合计 ÷ 额定合计</div>
    </dl>
    <p>U01 按泵统计，P101 同时服务 C01、C02 也只计一次。机组等权和总功率比仅供对照。</p>
  </section>
</template>

<style scoped>
.actions,.groups{display:flex;flex-wrap:wrap;gap:12px;justify-content:start}
[aria-pressed=true]{background:var(--tint);border-color:var(--cyan);color:var(--cyan)}
table{width:100%;border-collapse:collapse}
caption{text-align:left;padding:14px 0 6px;color:var(--muted)}
th,td{padding:10px 4px;border-bottom:1px solid var(--line);text-align:right}
th:first-child{text-align:left}
del{color:var(--muted)}
dl{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;font-size:13px;color:var(--muted)}
dl div{padding:14px;background:var(--raised)}
dl div:first-child{background:var(--tint)}
dd{margin:4px 0;font-size:24px;font-weight:bold;color:var(--ink)}
dl div:first-child dd{color:var(--cyan)}
@media(max-width:600px){
  dl{grid-template-columns:1fr}
  dl div{display:grid;grid-template-columns:1fr auto;padding:8px}
  dd{grid-row:1/3;grid-column:2;align-self:center}
  th,td{font-size:13px;padding:8px 2px}
}
</style>
