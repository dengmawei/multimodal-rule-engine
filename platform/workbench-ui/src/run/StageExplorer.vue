<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {readFailure} from '../shared/interaction.js';
import {readStages} from './stage-progress.js';
import {formatCount} from './backlog.js';
import StageProgress from './StageProgress.vue';
import StageOriginal from './StageOriginal.vue';

const props=defineProps({monitor:Object});
const emit=defineEmits(['shown']);
const run=ref(''),error=ref(''),busy=ref(false),result=shallowRef(null);
const selected=ref(0),original=shallowRef(null);
const curve=computed(()=>result.value?.curves[selected.value]);
let request;
function clear() {
  request?.abort();
  request=null;
  result.value=original.value=null;
  selected.value=0;
  busy.value=false;
  error.value='';
  emit('shown',false);
}
function deny() {
  clear();
  error.value='无权访问，已清除分段观测和受限证据。';
}
async function load(alert) {
  clear();
  const task=request=new AbortController();
  busy.value=true;
  try {
    const data=await readStages(props.monitor.api,run.value.trim(),task.signal,alert);
    if (task.signal.aborted) return;
    if (!data.curves.length) {
      error.value='未记录阶段采样，当前状态未知。';
      return;
    }
    if (data.pin) selected.value=data.curves.findIndex(c=>c.samples.includes(data.pin));
    result.value=data;
    emit('shown',true);
    run.value=data.id;
  } catch (e) {
    if (task.signal.aborted) return;
    if (readFailure(e)==='DENIED') return deny();
    error.value=e.status===404?'未找到可见的运行或异常，请核对登记和权限。':
      e.message==='AMBIGUOUS_STAGE'?'无法唯一定位原异常，请按运行 ID 核对各分支。':'无法核对阶段数据，请检查运行 ID 和服务连接。';
  } finally {
    if (!task.signal.aborted) busy.value=false;
  }
}
function label(curve) {
  const {compute,window:w}=curve.samples.at(-1).entry.progress;
  const c=w.context;
  return [c.graph.graphId+' 修订 '+c.graph.graphRevision,c.objectId,c.sourceId,c.nodeId,
    w.branch==='COMPLETE'?'完整分支':'及时分支',compute.stageId+' / '+compute.partitionId,
    '运行版 '+compute.version,'代次 '+compute.ownerEpoch].join(' · ');
}
// 提交头仅表示分区接管进度。即使已有提交，班次与自然日也可能分别等待定稿。
const windowStates={WAITING:'等待定稿',FINAL:'已定稿',MISSING:'缺少依据',EXPIRED:'依据已过期'};
function backupLabel(backup) {
  if(!backup)return '未观测';
  const {state,committedAt}=backup.observation;
  const label=({ENABLED:'已启用',DISABLED:'未启用',RETRYING:'重试中',CONFLICT:'冲突'})[state]??'状态未知';
  return label+' · 最近提交 '+(committedAt==null?'未提供':new Date(committedAt).toISOString());
}
// 撤权后旧分段可能尚未回收。只在同一运行、图修订与版本已明确中断时撤下该快照。
watch([result,()=>props.monitor.data],([data,snapshot])=>{
  if(!data)return;
  const stopped=snapshot?.items.some(row=>row.cause==='MANAGED_INTERRUPTED'&&row.operationId===data.id&&
    data.curves.some(c=>{
      const {window,compute}=c.samples[0].entry.progress;
      return compute.version===row.version&&window.context.graph.graphId===row.graphId&&
        window.context.graph.graphRevision===row.graphRevision;
    }));
  if(stopped){
    clear();
    error.value='受管计算已中断，已撤下中断前的分段快照。';
  }
});
onBeforeUnmount(clear);
</script>
<template>
  <section aria-label="运行阶段查询" class="explorer">
    <form class="obs-line" @submit.prevent="load(false)">
      <input aria-label="分段观测运行 ID" placeholder="运行 ID" v-model="run" maxlength="128" :disabled="busy">
      <button :disabled="busy||!run.trim()">查询分段进度</button>
      <button type="button" class="text-button" :disabled="busy" @click="load(true)">定位最近异常</button>
      <button type="button" v-if="busy||result" @click="clear">{{busy?'取消查询':'关闭分段诊断'}}</button>
    </form>
    <p v-if="busy" role="status">正在读取阶段记录…</p>
    <p v-if="error" role="alert" class="obs-warning">{{error}}</p>
    <template v-if="curve">
      <p v-if="result.truncated||result.more" class="obs-warning">记录已截断，仅在可见采样内比较峰值。</p>
      <div class="obs-line context">
        <strong>运行 {{result.id}} · {{curve.samples.length}} 个采样点</strong>
        <select v-if="result.curves.length>1" v-model="selected" aria-label="选择分区与分支" @change="original=null">
          <option v-for="(c,i) in result.curves" :value="i" :key="c.key">{{label(c)}}</option>
        </select>
        <span v-else>{{label(curve)}}</span>
        <small>独立分段快照，重新查询可更新。目标确认按绑定累计，运行列表另取摘要。</small>
      </div>
      <StageProgress :key="curve.key" :curve="curve" :initial="curve.samples.includes(result.pin)?result.pin:null"
        @locate="original=$event" @change="original=null">
        <template #summary="{point}">
          <div class="obs-line" aria-label="分区提交与目标确认" role="group">
            <strong>{{point.entry.progress.window.context.nodeId}} / {{point.entry.progress.compute.partitionId}}</strong>
            <span>计算头 {{point.entry.progress.compute.committed}}</span>
            <span v-if="point.entry.progress.window.branch==='TIMELY'">
              及时分支 · {{windowStates[point.entry.progress.window.state]}}
            </span>
            <span v-for="t in point.entry.progress.targets" :key="JSON.stringify([t.targetId,t.bindingRevision])">
              目标 {{t.targetId}} · 绑定 {{t.bindingRevision}} · 累计确认 {{t.confirmed}} 笔
            </span>
          </div>
          <p>事件 {{point.entry.progress.window.context.eventId}} · {{point.reasons.join('、')||'未报告异常'}}</p>
          <p v-for="lane in point.entry.progress.source?.lanes" :key="JSON.stringify([lane.deviceId,lane.partition])">
            设备 {{lane.deviceId}} · 来源分区 {{lane.partition}} · 下一位置 {{lane.next}}
          </p>
          <p v-for="a in point.entry.progress.window.attempts" :key="a.original.attemptId">
            目标 {{a.original.targetId}} · 原尝试 {{a.original.attemptId}} · 已发送 {{a.sendCount}} 次 ·
            {{a.receipt==='CONFIRMED'?'回执已确认':'回执未知'}}
          </p>
        </template>
        <template #default="{point,latest}">
          <div class="obs-line positions">
            <span>计算耗时 {{point.computeNanos==null?'未提供':formatCount(point.computeNanos)+' ns'}}</span>
            <span>提交耗时 {{point.commitNanos==null?'未提供':formatCount(point.commitNanos)+' ns'}}</span>
            <span>已投影 {{point.entry.progress.projection?.applied??'未知'}}</span>
            <span>检查点 {{point.entry.progress.projection?.checkpoint??'未知'}}</span>
            <span>交付已扫描至 {{point.entry.progress.projection?.scanned??'未知'}}</span>
            <span>登记动作 {{point.entry.progress.timers?.pending??'未知'}} 项</span>
            <span>备份 {{backupLabel(point.entry.progress.backup)}}</span>
          </div>
          <p v-if="point.entry.progress.backup" class="muted">原始备份独立记录，正式接收和目标确认需分别核对。</p>
          <StageOriginal v-if="original===point.entry" :key="point.entry.sequence" :entry="point.entry"
            :monitor="monitor" :latest="latest&&!result.more" @denied="deny" @close="original=null"/>
        </template>
      </StageProgress>
    </template>
  </section>
</template>
<style scoped>
.explorer {margin-top:12px;overflow-wrap:anywhere}
.context {background:var(--raised);padding:10px 12px;margin-top:10px;border-left:3px solid var(--cyan)}
.context small {margin-left:auto}
.context select {max-width:100%}
.positions {margin-top:12px;color:var(--muted)}
</style>
