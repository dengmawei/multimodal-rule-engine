<script setup>
import {onBeforeUnmount,shallowReactive,watch} from 'vue';
import {deliveryLabel,evidenceKey,frameKey,label} from './diagnostics.js';

const props=defineProps({row:{type:Object,required:true},monitor:{type:Object,required:true}});
const checks=shallowReactive(new Map());
const key=(kind,item)=>evidenceKey(props.row,kind,item);
function retain(keys) {
  for (const [id,check] of checks) {
    if (keys.has(id)) continue;
    check.request?.abort();
    checks.delete(id);
  }
}
// 普通轮询不打断慢查证。仅相同运行、代次、原帧或目标责任且仍未决时保留结果。
watch([()=>props.row,()=>props.monitor.phase],([row,phase])=>{
  const keys=new Set();
  if (phase==='LIVE') {
    for (const kind of ['frames','deliveries']) {
      for (const item of row[kind]) keys.add(key(kind,item));
    }
  }
  retain(keys);
});
onBeforeUnmount(()=>retain(new Set()));
async function inspect(kind,item) {
  const id=key(kind,item);
  if (checks.get(id)?.request || props.monitor.phase!=='LIVE') return;
  const request=new AbortController();
  checks.set(id,{request,result:'查询中…'});
  let result;
  try {
    result=await props.monitor.api.inspect(props.row,kind,item,request.signal);
  } catch {
    result='查询不可用，结果未知';
  }
  // 切换样本、分区持有者或空间后，旧查询不再拥有当前行。
  if (!request.signal.aborted) checks.set(id,{result});
}
</script>
<template>
  <div class="obs-evidence">
    <section><h3>阶段队列</h3>
      <p v-for="q in row.queues" :key="q.stageId+'-'+q.partitionId">
        {{q.stageId}} / {{q.partitionId}} · {{label(q.state)}} · 占用 {{q.depth}} / {{q.capacity}} · 等待 {{q.waitMillis}} ms
      </p>
      <p v-if="!row.queues.length">未提供</p>
    </section>
    <section><h3>{{row.cause==='FAILED'?'失败输入位置':'来源位置'}}</h3>
      <p v-for="s in row.sources" :key="s.sourceInstance+'-'+s.sourcePartition">
        {{s.sourceInstance}} / {{s.sourcePartition}} · 偏移 {{s.offset}}
      </p>
      <p v-if="!row.sources.length">未提供</p>
    </section>
    <section><h3>{{row.cause==='FAILED'&&row.commit==='NOT_COMMITTED'?'此前分区提交':'分区提交'}}</h3>
      <p v-if="row.commit==='UNCONFIRMED'">仅按原帧查证提交结果，不会再次提交。</p>
      <div v-for="f in row.frames" :key="frameKey(f)">
        <p>{{f.stageId}} / {{f.partitionId}} · 序号 {{f.commitSeq}} · 阶段下一位置 {{f.nextPosition}} · {{label(f.state)}}</p>
        <small class="mono">{{f.frameDigest}}</small>
        <button v-if="f.state==='UNCONFIRMED'" class="text-button" :disabled="monitor.phase!=='LIVE'||!!checks.get(key('frames',f))?.request"
          @click="inspect('frames',f)">查询原帧</button>
        <strong role="status">{{checks.get(key('frames',f))?.result}}</strong>
      </div>
      <p v-if="!row.frames.length">未提供</p>
    </section>
    <section><h3>恢复边界</h3>
      <p v-for="r in row.recovery" :key="r.stageId+'-'+r.partitionId">
        {{r.stageId}} / {{r.partitionId}} · {{label(r.state)}} · 可恢复至 {{r.recoverableSeq??'未知'}}
        · 需恢复至 {{r.requiredSeq??'未知'}} <strong class="obs-wait" v-if="r.gap">缺口 {{r.gap}}</strong>
      </p>
      <p v-if="!row.recovery.length">未提供</p>
    </section>
  </div>
  <section class="obs-targets"><h3>逐目标交付</h3>
    <p v-if="row.deliveryBacklog!=null">当前运行段待结清 {{row.deliveryBacklog}} 笔（含回执待确认）</p>
    <div v-for="d in row.deliveries" :key="d.effectId">
      <div class="obs-line">
        <strong>目标 {{d.targetId}} · 绑定 {{d.bindingVersion}}</strong>
        <span>{{deliveryLabel(d.state)}}</span>
        <span v-if="d.waitMillis!=null">目标等待 {{d.waitMillis}} ms</span>
        <span v-if="d.receiptId">回执 {{d.receiptId}}</span>
        <button v-if="d.state==='UNKNOWN'&&d.attemptId" class="text-button" :disabled="monitor.phase!=='LIVE'||!!checks.get(key('deliveries',d))?.request"
          @click="inspect('deliveries',d)">查询原回执</button>
        <span v-else-if="d.state==='UNKNOWN'" class="obs-wait">缺少原尝试标识，无法查证。</span>
        <strong role="status">{{checks.get(key('deliveries',d))?.result}}</strong>
      </div>
      <p v-if="d.state==='UNKNOWN'&&d.attemptId">查证只读取目标回执，不会重新发送。交付状态以最新运行记录为准。</p>
      <p>输出 {{d.outputId}} · 效果 {{d.effectId}} · 尝试 {{d.attemptId??(d.state==='PENDING'?'尚未发送':'未提供')}}</p>
      <small class="mono">{{d.payloadDigest}}</small>
    </div>
    <p v-if="!row.deliveries.length">未提供交付记录</p>
  </section>
</template>
