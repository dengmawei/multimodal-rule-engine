<script setup>
import {computed,ref,watch} from 'vue';
import {managedReport,requestKey} from './managed-transfer.js';

const props=defineProps({row:Object,monitor:Object});
defineEmits(['back']);
const panel=ref(null),waiting=ref(null);
const report=computed(()=>{
  try{return managedReport(props.row,props.monitor.api.space);}
  catch{return null;}
});
const view=computed(()=>report.value?.view);
const command=computed(()=>view.value?.command);
// 轮询可能带回另一项命令。保留原请求范围，不能用最近一次成功解锁未知操作。
watch(view,value=>{
  if(!value)return;
  if(!waiting.value&&!value.command.decision)waiting.value={key:requestKey(value),request:value.command.request};
  if(waiting.value?.key===requestKey(value)&&value.command.decision)waiting.value=null;
},{immediate:true});

function locate(index){
  const part=panel.value.querySelectorAll('article')[index];
  part.focus();
  part.scrollIntoView({block:'center'});
}
defineExpose({focus(){panel.value.focus();panel.value.scrollIntoView({block:'center'});}});
</script>

<template>
  <section ref="panel" tabindex="-1" aria-label="受管版本交接" class="managed">
    <header>
      <h3>受管版本交接</h3>
      <button class="text-button" @click="$emit('back')">返回运行诊断</button>
    </header>
    <p v-if="!report" class="wait" role="alert">交接记录与当前运行无法核对，仅可重新读取。</p>
    <template v-else>
      <p v-if="monitor.phase!=='LIVE'" class="wait">非实时快照，不能据此判断当前写权。</p>
      <strong>运行版 {{view.version}} · 控制修订 {{view.revision}}</strong>
      <p v-if="view.interrupted" role="alert" class="wait">计算已中断。撤权保留原责任，不生成告警恢复，也不表示已经排空。</p>
      <p v-for="c in report.calendars" :key="c.node">节点 {{c.node}} · 日历 {{c.id}} V{{c.version}} · {{c.zone}} · {{c.labels}}</p>
      <div class="decision" role="status">
        <template v-if="waiting&&waiting.key!==requestKey(view)">
          原请求 {{waiting.request}} 结果仍未知，本次观测未返回同一命令。
        </template>
        <template v-else>
          <strong>{{report.action}} · {{report.status}}</strong> · 原请求 {{command.request}}
          <span v-if="command.target"> · 目标 {{command.target}}</span>
          <span v-if="command.move"> · {{command.move.stage}} / {{command.move.partition}} → {{command.worker}}</span>
          <p>{{report.reason}}</p>
          <p v-if="command.decision">决定时运行版 {{command.decision.version}} · 修订 {{command.decision.revision}}</p>
          <p v-if="report.boundary">申请边界 {{report.boundary}}</p>
        </template>
        <button v-if="waiting" class="secondary" :disabled="monitor.phase!=='LIVE'||monitor.loading"
          @click="monitor.refresh">刷新观测核对原请求</button>
      </div>
      <p>以下为各分区的接管原点，未提供实时提交头。未结标记仅反映接管时状态。</p>
      <button v-for="item in report.open" :key="item.index" class="secondary jump"
        @click="locate(item.index)">定位 {{item.stage}} / {{item.partition}} · {{item.labels}}</button>
      <article v-for="(part,i) in view.partitions" :key="JSON.stringify([part.stage,part.partition])" tabindex="-1">
        <strong>{{part.stage}} / {{part.partition}}</strong>
        <span>登记执行者 {{part.worker}} · 代次 {{part.epoch}} · {{part.keys}} 个键</span>
        <span>原点提交序号 {{part.originCommit}}</span>
        <span v-for="(position,channel) in part.positions" :key="channel">通道 {{channel}} 接续位置 {{position}}</span>
        <span v-if="part.pendingDelivery" class="wait">原尝试标识及目标未提供，无法查证交付。</span>
        <span v-if="part.alarms.length||part.windows.length||part.pendingHandoff" class="wait">
          {{report.open.find(item=>item.index===i)?.labels}}
        </span>
      </article>
    </template>
    <p class="muted">仅供核对。未提供候选计划、运行偏好、操作授权和独立交付写权，不能发布、启动或换权。</p>
  </section>
</template>

<style scoped>
.managed{background:var(--surface);color:var(--ink);padding:1rem;overflow-wrap:anywhere;font-variant-numeric:tabular-nums}
header,article{display:flex;flex-wrap:wrap;align-items:baseline;gap:.35rem 1rem}
header{justify-content:space-between}
p,h3{margin:.4rem 0}
.decision{border-left:3px solid var(--cyan);padding:.6rem .85rem;background:var(--raised);margin:.8rem 0}
.wait{color:var(--amber)}
.jump{max-width:100%;white-space:normal;margin:.4rem .5rem .5rem 0}
article{padding:.7rem 0;border-top:1px solid var(--line)}
article strong{color:var(--cyan)}
article:focus,.managed:focus{outline:2px solid var(--cyan);outline-offset:2px}
</style>
