<script setup>
import {computed,ref,watch} from 'vue';
import BacklogChart from './BacklogChart.vue';
import {formatCount,peakIndex} from './backlog.js';

const props=defineProps({archive:Object});
const index=ref(peakIndex(props.archive.points));
const pinned=ref(false);
const sample=computed(()=>props.archive.points[index.value]);
// 只允许固定同一档案的证据。后续同名响应若改变了原点，解除固定并提示重新核对。
const changed=ref(false);
watch(sample,(next,old)=>{
  if (pinned.value && Object.keys(old).some(k=>next[k]!==old[k])) {
    pinned.value=false;
    changed.value=true;
  }
});
const exact=computed(()=>props.archive.exact);
</script>
<template>
  <details class="archive">
    <summary>查看历史提交积压 · {{archive.archiveId}} · 双端小时轮</summary>
    <div class="layout">
      <section aria-label="历史积压曲线">
        <h3>来源实收与双端共同确认差额</h3>
        <div class="obs-line legend"><span>未提交</span><span>提交后待确认</span></div>
        <BacklogChart :points="archive.points" :index="index" unit="条" :locked="pinned" @select="index=$event">
          <button class="primary" :aria-pressed="pinned" @click="pinned=!pinned;changed=false">
            {{pinned?'解除固定':'固定采样证据'}}
          </button>
        </BacklogChart>
        <p v-if="changed" role="alert" class="obs-warning">原采样已变化，请重新核对。</p>
        <small>每分钟取差额最大的逐秒采样点。此轮未记录最老等待和备份积压。</small>
      </section>
      <section aria-label="历史采样对账">
        <h3>{{pinned?'已固定':'选中'}} · {{sample.label}}</h3>
        <dl>
          <dt>计算未提交</dt><dd>{{formatCount(sample.before)}} 条</dd>
          <dt>提交后待确认</dt><dd>{{formatCount(sample.after)}} 条</dd>
          <dt>来源实收</dt><dd>{{formatCount(sample.received)}}</dd>
          <dt>已提交</dt><dd>{{formatCount(sample.done)}}</dd>
          <dt>目标 A / B 确认</dt><dd>{{formatCount(sample.a)}} / {{formatCount(sample.b)}}</dd>
        </dl>
        <p v-if="sample.count" class="obs-warning">{{sample.before>sample.after?'优先检查来源接管、计算与提交耗时。':'优先检查目标领取与确认耗时。'}}仅凭差额无法判定根因。</p>
        <small>精确截止另按计划量核对，差额 {{formatCount(exact.sourceGap+exact.count)}} 条。
          来源前 {{formatCount(exact.sourceGap)}}，提交前 {{formatCount(exact.before)}}，提交后 {{formatCount(exact.after)}}。</small>
      </section>
    </div>
  </details>
</template>
<style scoped>
.archive {margin-top:12px;border-block:1px solid var(--line);padding-block:10px}
summary {cursor:pointer;color:var(--cyan);font-weight:700}
.layout {display:grid;grid-template-columns:minmax(0,2fr) minmax(310px,1fr);gap:24px;margin-top:16px}
.legend {margin-top:8px}
.legend span::before {content:'';display:inline-block;width:16px;height:4px;background:var(--cyan);vertical-align:middle;margin-right:6px}
.legend span+span::before {background:var(--amber)}
dl {display:grid;grid-template-columns:auto auto;gap:6px}
dd {margin:0;text-align:right;font-weight:700}
@media(max-width:960px){.layout {grid-template-columns:minmax(0,1fr)}}
</style>
