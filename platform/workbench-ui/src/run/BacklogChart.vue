<script setup>
import {computed} from 'vue';
import {formatCount,peakIndex} from './backlog.js';

/** @typedef {{label:string,count:bigint|null,before?:bigint,after?:bigint}} Bar */
const props=defineProps({
  points:/** @type {import('vue').PropType<Bar[]>} */(Array),index:Number,unit:String,locked:Boolean
});
const emit=defineEmits(['select']);
const slide=event=>emit('select',event.target.valueAsNumber);
const peak=computed(()=>peakIndex(props.points));
const max=computed(()=>props.points[peak.value]?.count??0n);
// 仅把柱高比例转换为浮点，读数、比较与差额始终保留原精度。
const height=value=>max.value>0n?Number(10000n*value/max.value)/100+'%':'0%';
const description=p=>p.label+' · '+formatCount(p.count)+(p.count==null?'':' '+props.unit);
</script>
<template>
  <div class="chart">
    <div class="plot">
      <div class="scale">{{peak<0?'未提供':formatCount(max)+' '+unit}}</div>
      <div class="bars" aria-hidden="true">
        <button v-for="(point,i) in points" :key="i" tabindex="-1" :disabled="locked"
          :class="{chosen:i===index}" :title="description(point)" @click="emit('select',i)">
          <template v-if="point.count!=null">
            <i v-if="point.after" class="after" :style="{height:height(point.after)}"/>
            <i :style="{height:height(point.before??point.count)}"/>
          </template>
          <span v-else>–</span>
        </button>
      </div>
    </div>
    <div class="ticks"><span>{{points[0].label}}</span><span v-if="points.length>1">{{points.at(-1).label}}</span></div>
    <input type="range" aria-label="选择采样时刻" :disabled="locked||points.length<2"
      min="0" :max="points.length-1" :value="index" :aria-valuetext="description(points[index])"
      @input="slide">
    <div class="obs-line">
      <strong aria-live="polite">{{description(points[index])}}</strong>
      <button :disabled="locked||peak<0" @click="emit('select',peak)">定位全程峰值</button>
      <slot/>
    </div>
  </div>
</template>
<style scoped>
.chart {min-width:0;margin-top:12px}
.plot {position:relative;padding-top:24px}
.scale {position:absolute;inset:0 0 auto;color:var(--muted);font-size:12px}
.bars {height:144px;display:flex;background:repeating-linear-gradient(var(--line) 0 1px,transparent 1px 25%);border-bottom:1px solid var(--control)}
.bars button {flex:1;min-width:0;display:flex;flex-direction:column;justify-content:end;align-items:center;
  gap:0;padding:0;border:none;border-radius:0;background:transparent;opacity:.53}
.bars button.chosen,.bars button:hover:enabled {opacity:1;background:var(--tint);box-shadow:inset 0 2px var(--cyan)}
i {display:block;width:min(80%,48px);background:var(--cyan)}
i.after {background:var(--amber);min-height:1px}
.ticks {display:flex;justify-content:space-between;font-size:12px;color:var(--muted);margin:5px 0}
input[type=range] {display:block;width:100%;margin:0 0 10px;padding:0;accent-color:var(--cyan);cursor:pointer}
strong {color:var(--cyan);margin-right:auto;font-size:16px}
</style>
