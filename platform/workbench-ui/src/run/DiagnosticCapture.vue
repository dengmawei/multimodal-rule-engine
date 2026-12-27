<script setup>
import {onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {GraphApi} from '../api/graph-api.js';
import {identity,revision} from '../preview/wire-values.js';
import {readFailure} from '../shared/interaction.js';

const props=defineProps({monitor:Object,row:Object,node:Object,limited:Boolean});
const emit=defineEmits(['denied']);
const api=props.monitor.api;
const labels={LIMIT:'已达到 8 条上限',EXPIRED:'15 秒取样已结束，样本已清除',STOPPED:'已提前停止',
  CHANGED:'原观测已变化，样本已清除',REVOKED:'取样权限已撤销，样本已清除',UNAVAILABLE:'取样不可用，样本已清除'};
const active=ref(false),status=ref(''),samples=ref([]),report=shallowRef(null),running=ref(false);
let timer,deadline,expiresAt,task,windowId,target;

function release() {
  clearTimeout(timer);
  task?.abort();
  task=null;
  if (windowId) {
    const scope=target,id=windowId;
    void request(scope,id,true).then(reply=>{
      if (scope!==target) return;
      if (reply.windowId!==id) finish('UNAVAILABLE');
      else if (reply.reason!=='STOPPED') finish(['EXPIRED','REVOKED'].includes(reply.reason)?reply.reason:'UNAVAILABLE');
    }).catch(error=>{
      if (scope===target) finish(readFailure(error)==='DENIED'?'REVOKED':'UNAVAILABLE');
    });
  }
  windowId=null;
  active.value=false;
  running.value=false;
}
function finish(reason) {
  release();
  status.value=labels[reason]??'';
  // 提前停止和达到上限只结束采集，不延长样本使用权。原窗口到期也要撤销在途试算。
  if (!['STOPPED','LIMIT'].includes(reason) || !samples.value.length) {
    clearTimeout(deadline);
    samples.value=[];
    target=null;
  }
  report.value=null;
  if (reason==='REVOKED') emit('denied');
}
function request(scope,id,stop,signal) {
  return api.client.call(api.base+'/'+identity(scope.operationId)+'/captures','POST',
    {target:scope,windowId:id,stop},signal,{timeoutMillis:5000});
}
async function poll() {
  const current=task;
  try {
    const reply=await request(target,windowId,false,current.signal);
    if (current!==task) return;
    if (windowId && windowId!==reply.windowId) throw new Error();
    windowId=identity(reply.windowId);
    if (performance.now()>=expiresAt) return finish('EXPIRED');
    if (reply.sample) {
      const {position,row}=reply.sample;
      if (samples.value.length>=8 || revision(position)<=revision(samples.value.at(-1)?.position??'0')
          || !Number.isSafeInteger(row.atMillis) || row.atMillis<0 || !identity(row.sourceNodeId)
          || !identity(row.assetId) || !Object.keys(row.values).length || !Object.values(row.values).every(Number.isFinite))
        throw new Error();
      samples.value.push(reply.sample);
    }
    if (reply.reason!=='ACTIVE') {
      windowId=null;
      finish(Object.hasOwn(labels,reply.reason)?reply.reason:'UNAVAILABLE');
    } else timer=setTimeout(poll,1000);
  } catch (error) {
    if (current===task) finish(readFailure(error)==='DENIED'?'REVOKED':'UNAVAILABLE');
  }
}
function start() {
  finish();
  const {operationId,graphId,runScope,version,ownerEpoch,groupId,eventId}=props.row;
  target={operationId,graphId,runScope,version,ownerEpoch,groupId,eventId,nodeId:props.node.nodeId};
  task=new AbortController();
  active.value=true;
  expiresAt=performance.now()+15000;
  deadline=setTimeout(()=>finish('EXPIRED'),15000);
  void poll();
}
// 只把本页已授权的短窗口交给原修订的隔离接口，不带正式许可、游标或交付目标。
async function trial() {
  if (performance.now()>=expiresAt) return finish('EXPIRED');
  const current=task=new AbortController();
  running.value=true;
  report.value=null;
  const {graphRevision,planFingerprint,graphId}=props.row;
  const rows=samples.value.map(s=>s.row);
  const startMillis=Math.max(0,rows[0].atMillis-1),endMillis=Math.max(startMillis+1,rows.at(-1).atMillis);
  try {
    const result=await new GraphApi(api.client,api.space).samplingTrial(graphId,{
      base:{graphRevision,planFingerprint},candidate:null,selectedNodeId:props.node.nodeId,
      startMillis,endMillis,captureLimit:512,rows,simulatedPoints:[],preview:null,expectations:[]
    },current.signal);
    if (current!==task) return;
    if (performance.now()>=expiresAt) return finish('EXPIRED');
    report.value=result.base;
  } catch (error) {
    if (current!==task) return;
    if (readFailure(error)==='DENIED') finish('REVOKED');
    else status.value='隔离试算未完成，请核对原修订和权限';
  } finally {
    if (current===task) running.value=false;
  }
}
watch(()=>props.monitor.phase,phase=>{if(phase!=='LIVE') finish();});
onBeforeUnmount(()=>finish());
</script>
<template>
  <div class="obs-line">
    <button v-if="!active" :disabled="running||monitor.phase!=='LIVE'" @click="start">限时取样</button>
    <button v-else @click="finish('STOPPED')">停止取样</button>
    <small>最多 15 秒、8 条，到期清除。<template v-if="!limited">转试算将发送到隔离环境。</template></small>
    <span role="status">{{active?'取样中':status}} · {{samples.length}} 条</span>
    <template v-if="samples.length&&!active">
      <button v-if="!limited" :disabled="running" @click="trial">{{running?'试算中':'转隔离试算'}}</button>
      <button @click="finish()">清除样本</button>
    </template>
  </div>
  <p v-if="report" role="status">隔离运行 {{report.evidence.runScope}} · 已处理 {{report.evidence.processed}} 条
    · {{report.complete?'观察完成，未设置断言':'覆盖不足'}} · 捕获 {{report.evidence.observations.length}} 条</p>
</template>
