<script setup>
import {computed,ref,watch} from 'vue';
import {formatCount} from './backlog.js';
import BacklogChart from './BacklogChart.vue';

const props=defineProps({curve:Object,selected:String,initial:Object});
const emit=defineEmits(['locate','change']);
const stamp=s=>s.entry?.sequence??s.observedAt;
const metric=ref('count'),selection=ref(null),at=ref(props.initial?stamp(props.initial):null),lost=ref(false);
const lane=computed(()=>{
  const {lanes,samples}=props.curve;
  const current=lanes.filter(l=>l.nodeId===props.selected);
  // 同一输出节点可绑定多个目标。优先展开仍有积压的一行，首因仍由控制服务给出。
  if (props.curve.samples[0].entry&&!selection.value) {
    const values=point.value.values;
    return lanes.find(l=>values.get(l.key)?.receipts?.unknown>0n) ??
      lanes.find(l=>l.key==='compute'&&values.get(l.key)?.count>0n) ??
      lanes.find(l=>values.get(l.key)?.count>0n) ?? lanes[0];
  }
  return lanes.find(l=>l.key===selection.value) ??
    current.find(l=>samples.at(-1).values.get(l.key)?.count>0n) ?? current[0] ?? lanes[0];
});
const index=computed(()=>at.value==null?props.curve.samples.length-1:
  props.curve.samples.findIndex(s=>stamp(s)===at.value));
const point=computed(()=>props.curve.samples[index.value]);
const receipts=computed(()=>point.value.values.get(lane.value.key)?.receipts);
const series=computed(()=>props.curve.samples.map(({observedAt,label,values})=>({
  label:label??observedAt.slice(11,19),count:values.get(lane.value.key)?.[metric.value]??null
})));
function pick(i) {
  emit('change');
  selection.value=lane.value.key;
  at.value=i<0?null:stamp(props.curve.samples[i]);
  lost.value=false;
}
// 只持有时间和阶段键，轮询时重新核验。授权投影已移除的时点不能按数组下标换成新证据。
watch(()=>props.curve,curve=>{
  if ((at.value && index.value<0) || (selection.value && !curve.lanes.some(l=>l.key===selection.value))) {
    at.value=selection.value=null;
    lost.value=true;
  }
});
</script>
<template>
  <section class="progress" aria-label="分段积压诊断">
    <div class="obs-line">
      <h3>分段积压</h3>
      <span>{{at?'已选时刻':'最近采样'}} · {{point.label??point.observedAt}}</span>
      <button v-if="at" class="text-button" @click="pick(-1)">{{point.entry?'返回末点':'跟随最新采样'}}</button>
    </div>
    <slot name="summary" :point="point"/>
    <p v-if="lost" role="status" class="obs-warning">原采样不再可见，已回到最近观测。</p>
    <div class="layout">
      <div>
        <div class="stage head"><span>阶段</span><span>积压</span><span>最老等待</span><span>等待类型</span></div>
        <button v-for="l in curve.lanes" :key="l.key" class="stage" :aria-pressed="lane.key===l.key"
          @click="selection=l.key">
          <span>{{l.title}}<small v-if="!point.entry">{{l.nodeId}}</small></span>
          <b>{{formatCount(point.values.get(l.key)?.count)}}{{point.values.get(l.key)?.count!=null?' '+(l.unit??'条'):''}}</b>
          <span>{{formatCount(point.values.get(l.key)?.age)}}{{point.values.get(l.key)?.age!=null?' ms':''}}</span>
          <span>{{point.values.get(l.key)?.wait??'未提供'}}</span>
        </button>
      </div>
      <div>
        <div class="obs-line">
          <strong>{{lane.title}}</strong>
          <select v-model="metric" aria-label="趋势指标">
            <option value="count">{{point.entry?'积压数量':'积压条数'}}</option><option value="age">最老等待</option>
          </select>
        </div>
        <BacklogChart :points="series" :index="index" :unit="metric==='count'?(lane.unit??'条'):'ms'" @select="pick">
          <button class="primary" @click="emit('locate',point.entry??lane.nodeId)">定位节点 {{lane.nodeId}}</button>
        </BacklogChart>
        <p v-if="receipts">已确认 {{formatCount(receipts.confirmed)}} · 待发送 {{formatCount(receipts.pending)}}
          <template v-if="receipts.inFlight!=null">· 在途 {{formatCount(receipts.inFlight)}}，其中</template>
          <template v-else> · </template>回执未知 {{formatCount(receipts.unknown)}}</p>
        <small>按采样顺序显示，横线表示未提供。节点定位沿用原事件的运行版。</small>
      </div>
    </div>
    <slot :point="point" :latest="index===curve.samples.length-1"/>
  </section>
</template>
<style scoped>
.progress {border-block:1px solid var(--line);padding-block:14px;margin-top:12px}
.layout {display:grid;grid-template-columns:minmax(400px,1fr) minmax(0,1fr);gap:24px;margin-top:10px}
.stage {display:grid;grid-template-columns:1.35fr 1fr 1fr 1fr;align-items:center;gap:6px;
  width:100%;padding:7px 10px;text-align:right;background:none;border:0;border-radius:0;
  border-bottom:1px solid var(--line);font-size:13px;overflow-wrap:anywhere}
.stage span:first-child {text-align:left}
.stage[aria-pressed=true] {box-shadow:inset 3px 0 var(--cyan);background:var(--tint);color:var(--cyan)}
.head {background:var(--raised);color:var(--muted)}
strong {margin-right:auto}
small {margin-top:4px}
@media(max-width:1080px){.layout {grid-template-columns:minmax(0,1fr);gap:16px}}
@media(max-width:520px){.stage {padding:6px 4px;gap:4px;font-size:12px}}
</style>
