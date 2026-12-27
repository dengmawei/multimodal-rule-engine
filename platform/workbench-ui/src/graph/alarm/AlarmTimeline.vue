<script setup>
import {readings, horizon} from './samples.js';

defineProps({result:Object, independent:Boolean});
const x = sec => 70 + sec * 3;
const y = value => 22 + (95 - value) * 5;
const segments = readings.map(({at,temperature},i) => ({
  at, temperature, next:readings[i + 1], until:readings[i + 1]?.at ?? horizon
}));
</script>

<template>
  <div class="plot">
    <svg viewBox="0 0 768 204" role="img" aria-label="机组均温、缺测区间与告警开启时段，单位为摄氏度和秒">
      <g v-for="second in [0,40,50,100,120,150,170,200,220]" :key="second">
        <path :d="'M'+x(second)+' 24V171'" stroke="var(--line)"/>
        <text :x="x(second)" y="188" text-anchor="middle">{{second}}</text>
      </g>
      <text x="752" y="188">秒</text>
      <text x="10" y="17">均温 ℃</text>
      <g v-for="s in segments" :key="s.at">
        <g v-if="s.temperature===null">
          <rect :x="x(s.at)" y="22" :width="x(s.until)-x(s.at)" height="100" fill="var(--warning)"/>
          <text :x="x((s.at+s.until)/2)" y="16" text-anchor="middle" class="warn">缺测</text>
        </g>
        <g v-else>
          <path :d="'M'+x(s.at)+' '+y(s.temperature)+'H'+x(s.until)+(s.next?.temperature!=null?'V'+y(s.next.temperature):'')"
            fill="none" stroke="var(--cyan)" stroke-width="2.5"/>
          <text :x="x((s.at+s.until)/2)" :y="y(s.temperature)+(s.temperature>85?-7:s.temperature<=80?17:29)"
            text-anchor="middle">{{s.temperature}}</text>
        </g>
      </g>
      <text x="6" :y="y(85)+4" class="warn">触发 &gt;85</text>
      <path :d="'M70 '+y(85)+'H730'" stroke="var(--amber)" stroke-dasharray="5 4"/>
      <template v-if="independent">
        <text x="6" :y="y(80)+4" class="ok">恢复 ≤80</text>
        <path :d="'M70 '+y(80)+'H730'" stroke="var(--good)" stroke-dasharray="5 4"/>
      </template>
      <text x="6" y="161">开启</text>
      <rect x="70" y="147" width="660" height="18" fill="var(--line)"/>
      <rect v-for="s in result.spans" :key="s.start" :x="x(s.start)" y="147" :width="x(s.end)-x(s.start)" height="18" fill="var(--amber)"/>
      <g v-for="e in result.events" :key="e.eventId">
        <path :d="'M'+x(e.at)+' 145V168'" stroke="var(--ink)" stroke-width="2"/>
        <text :x="x(e.at)" y="139" :text-anchor="e.at>195 || (e.transition==='TRIGGERED'&&e.at>25)?'end':'start'">
          {{e.eventId}} · {{e.at}} s
        </text>
      </g>
    </svg>
  </div>
  <p class="totals" role="status">
    <strong>{{result.active ? result.active+' 仍开启' : '当前关闭'}}</strong>
    <span>累计开启 {{result.openSeconds}} 秒</span><span>累计超温 {{result.highSeconds}} 秒</span>
    <span>业务事件 {{result.events.length}} 条</span>
    <span v-if="result.due!==null">候选待验证至 {{result.due}} 秒</span>
  </p>
  <details>
    <summary>逐秒变化与事件身份</summary>
    <div class="plot">
      <table>
        <thead><tr><th>时刻</th><th>均温</th><th>判断与计时</th><th>告警状态</th><th>业务事件</th></tr></thead>
        <tbody><tr v-for="(row,i) in result.rows" :key="i">
          <td>{{row.at}} 秒</td><td>{{row.temperature===null?'未知':row.temperature+' ℃'}}</td>
          <td>{{row.reason}}</td><td>{{row.active?row.active+' 开启':'关闭'}}</td>
          <td>{{row.event ? row.event.episodeId+' / '+row.event.eventId+' '+row.reason : '—'}}</td>
        </tr></tbody>
      </table>
    </div>
  </details>
</template>

<style scoped>
svg{display:block;width:100%;min-width:650px;max-width:1050px}
text{fill:var(--muted);font-size:12px}
.warn{fill:var(--amber)}.ok{fill:var(--good)}
.totals{display:flex;gap:6px 18px;flex-wrap:wrap;margin:0}
</style>
