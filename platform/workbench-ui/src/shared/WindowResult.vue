<script setup>
import {computed} from 'vue';
import {resultText,seconds} from './window-evidence.js';

const props=defineProps({frame:{type:Object,required:true},expanded:Boolean});
const emit=defineEmits(['expand']);
function rememberDetails(event){
  if(event.currentTarget instanceof HTMLDetailsElement)emit('expand',event.currentTarget.open);
}
const coverage={VERIFIED:'完整',AS_RECEIVED:'按截止已收',PARTIAL:'部分参与',PENDING:'完整性待核实',UNAVAILABLE:'不可用'};
const samples=computed(()=>new Map(props.frame.samples.map(s=>[s.eventId,s])));
function offset(time){
  const {startMillis,endMillis}=props.frame.context;
  return (time-startMillis)*100/(endMillis-startMillis)+'%';
}
</script>
<template>
  <section class="window-result" aria-label="窗口依据">
    <h3 :class="{pending:frame.result.state!=='FINAL'}">
      {{resultText(frame.result)}} · {{coverage[frame.result.completeness]}}
      <span>{{frame.members.length}} / {{frame.expectedMembers}} 台参与</span>
    </h3>
    <p>{{frame.result.reason}}</p>
    <p class="muted">{{frame.branch==='TIMELY'?'及时截止 '+seconds(frame.cutoffMillis):
      '可信进度 '+(frame.trustedThroughMillis==null?'尚未提供':seconds(frame.trustedThroughMillis))}}　
      {{frame.finalizedAtMillis==null?'未定稿':'第 '+seconds(frame.finalizedAtMillis)+'定稿'}}</p>
    <div v-for="member in frame.members" :key="member.deviceId" class="member">
      <b>{{member.deviceId}} · {{member.mean}} {{frame.result.unit}}</b>
      <span>覆盖 {{seconds(member.coveredMillis)}}</span>
      <div class="track" aria-hidden="true">
        <i v-for="part in member.segments" :key="part.eventId"
          :style="{left:offset(part.startMillis),right:'calc(100% - '+offset(part.endMillis)+')'}"/>
      </div>
      <div class="parts">
        <span v-for="part in member.segments" :key="part.eventId">
          {{part.startMillis/1000}}–{{part.endMillis/1000}} 秒
          <b>{{samples.get(part.eventId).value}} {{frame.result.unit}}</b>
        </span>
      </div>
    </div>
    <details v-if="frame.samples.length" :open="expanded" @toggle="rememberDetails">
      <summary>按接管顺序核对读数</summary>
      <p v-for="sample in frame.samples" :key="sample.eventId">
        {{sample.deviceId}} · {{sample.value}} {{frame.result.unit}}　
        采样 {{seconds(sample.sampledAtMillis)}}，收到 {{seconds(sample.receivedAtMillis)}}，
        接管 {{seconds(sample.takenOverAtMillis)}}，有效至 {{seconds(sample.validUntilMillis)}}。
        {{sample.reason}}
      </p>
    </details>
  </section>
</template>
<style scoped>
.window-result{font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
h3,.member{display:flex;align-items:baseline;justify-content:space-between;flex-wrap:wrap;gap:4px}
h3{margin:0 0 5px;color:var(--good)}
h3.pending{color:var(--amber)}
h3 span,.member>span{font-size:13px;font-weight:400;color:var(--muted)}
p{margin:0 0 4px}
.member{margin-top:11px}
.track{position:relative;background:var(--line);height:8px;width:100%}
i{position:absolute;height:100%;background:var(--cyan);border-right:2px solid var(--surface)}
i:nth-child(even){background:var(--violet)}
.parts{display:flex;flex-wrap:wrap;gap:4px 14px;font-size:13px;color:var(--muted)}
.parts b{color:var(--ink)}
details{margin:8px 0 0}
</style>
