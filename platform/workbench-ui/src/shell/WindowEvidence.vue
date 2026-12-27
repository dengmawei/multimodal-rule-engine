<script setup>
import {computed,onMounted,ref,shallowRef} from 'vue';
import GraphCanvas from '../graph/GraphCanvas.vue';
import ObjectRevision from '../shared/ObjectRevision.vue';
import RuleViews from '../shared/RuleViews.vue';
import WindowResult from '../shared/WindowResult.vue';
import AttemptReceipt from '../shared/AttemptReceipt.vue';
import {seconds,resultText,deliveryText,frameKey} from '../shared/window-evidence.js';
import {useWorkspace} from './workspace.js';

const props=defineProps({snapshot:{type:Object,required:true},diagnosing:Boolean});
defineEmits(['diagnose','deny']);
const {client}=useWorkspace();
const {draft,frames,diagnostic,pin,signal}=props.snapshot;
const {context}=diagnostic;
const canvas=ref(null),tab=ref(pin.tab),selected=ref(context.nodeId);
const step=shallowRef(frames.find(f=>frameKey(f)===pin.step));
const back=()=>history.back();
const binding=Object.freeze({...draft.graph,nodeId:context.nodeId,readOnly:true});
const ports=new Map();
function node(id,label){
  if(!ports.has(id))ports.set(id,{nodeId:id,operatorType:label,fields:[]});
  return ports.get(id);
}
function field(port,title,direction,label){
  const list=node(port.nodeId,title).fields;
  if(!list.some(f=>f.id===port.portId&&f.direction===direction))
    list.push({id:port.portId,direction,label});
}
// 只投影原图已有的输入、窗口、下游引用，绝不构造可提交的图文档。
for(const input of draft.inputs){
  field(input.from,'采集测点','OUTPUT',input.deviceId+' · '+input.unit);
  field(input.to,'窗口均值','INPUT',input.deviceId);
}
field(draft.output,'窗口均值','OUTPUT','均值');
for(const output of draft.downstream)field(output,'结果输出','INPUT','均值 · '+draft.inputs[0].unit);
const graph={
  nodes:[...ports.values()],
  edges:[...draft.inputs.map(i=>({from:i.from,to:i.to})),...draft.downstream.map(to=>({from:draft.output,to}))]
    .map((edge,edgeId)=>({...edge,edgeId}))
};
const detail=computed(()=>ports.get(selected.value));
onMounted(()=>{
  // 窄屏先看结论，不能让下方画布的自动定位滚走标题与返回入口。
  if(!props.diagnosing&&tab.value==='canvas'&&matchMedia('(min-width:1051px)').matches)
    canvas.value?.locate(context.nodeId);
});
</script>
<template>
  <main class="window-evidence">
    <ObjectRevision :context="context" :title="diagnosing?'只读诊断':draft.title">
      <button v-if="diagnosing" class="secondary" @click="back">返回原窗口节点</button>
      <button v-else class="primary" @click="$emit('diagnose')">查看只读诊断</button>
    </ObjectRevision>
    <div v-if="diagnosing" class="evidence-body">
      <section class="proof">
        <h2>固定事件 · {{context.eventId}}</h2>
        <WindowResult :frame="diagnostic"/>
        <slot name="observation" :context="context"/>
      </section>
      <section class="proof" aria-label="提交与回执">
        <h2>{{diagnostic.computation==='COMMITTED'?'计算已提交':
          diagnostic.computation==='NOT_COMMITTED'?'计算未提交':'尚未观测到提交'}}</h2>
        <p :class="{pending:diagnostic.targets.some(t=>t.receipt!=='CONFIRMED')}">
          原时刻{{deliveryText(diagnostic.targets)}}
        </p>
        <AttemptReceipt v-for="row in diagnostic.targets" :key="JSON.stringify(row.original)" :row="row"
          :context="context" :client="client" :signal="signal" @denied="$emit('deny')"/>
        <slot name="operations" :context="context"/>
      </section>
    </div>
    <template v-else>
      <div class="policy">
        <b>窗口配置 · 只读</b> 按时长加权，再按设备等权　
        前值有效 {{seconds(draft.validityMillis)}}　每台覆盖 ≥ {{draft.minimumCoveragePercent}}%　
        至少 {{draft.minimumMembers}} 台
      </div>
      <RuleViews :binding="binding" :model-value="tab" @update:model-value="pin.tab=tab=$event">
        <template #business>
          <section class="proof">
            <h3>输入与有效期</h3>
            <p v-for="input in draft.inputs" :key="input.businessPointId">
              {{input.deviceId}} · {{input.businessPointId}}（{{input.unit}}）保持至下次采样或有效期结束。
            </p>
            <slot name="business" :binding="binding"/>
          </section>
        </template>
        <template #output>
          <section class="proof">
            <h3>下游字段</h3>
            <p v-for="out in draft.downstream" :key="out.nodeId+out.portId">
              {{draft.output.portId}} → {{out.nodeId}} · {{out.portId}}
            </p>
            <p class="muted">目标绑定以原运行的授权记录为准。</p>
          </section>
        </template>
        <template #trial><p class="limit">正在查看历史观测。请从原规则的授权编辑页发起隔离试算。</p></template>
        <template #release><p class="limit">历史快照只供核对。发布与启动分别需要重新授权。</p></template>
      </RuleViews>
      <div class="evidence-body">
        <div v-if="tab==='canvas'" class="diagram">
          <GraphCanvas ref="canvas" :graph="graph" :selected="selected" :writable="false" @select="selected=$event.nodeId">
            <template #default="{node}">
              <div class="graph-ports">
                <span v-for="f in node.fields" :key="f.id+f.direction" :data-port-id="f.id" :title="f.id"
                  :data-direction="f.direction" class="graph-port">{{f.label}}</span>
              </div>
              <small>{{node.nodeId===selected?'已选中 · ':''}}{{node.nodeId}}</small>
            </template>
          </GraphCanvas>
          <div class="selection">
            <b>{{detail.operatorType}} · {{selected}}</b>
            <button v-if="selected!==context.nodeId" class="text-button" @click="canvas.locate(context.nodeId)">定位原窗口</button>
            <span v-else>已选中原窗口节点</span>
          </div>
        </div>
        <section class="proof" :class="{wide:tab!=='canvas'}">
          <h2>定稿依据</h2>
          <div class="steps" role="group" aria-label="观察位置">
            <button v-for="f in frames" :key="frameKey(f)" :aria-pressed="step===f"
              @click="step=f;pin.step=frameKey(f)">
              <span>{{f.branch==='TIMELY'?'及时':'完整'}} · {{seconds(f.context.observedAtMillis)}}</span>
              <b>{{resultText(f.result)}}</b>
            </button>
          </div>
          <WindowResult :frame="step" :expanded="pin.expanded" @expand="pin.expanded=$event"/>
        </section>
      </div>
    </template>
    <footer>来源 {{context.sourceId}}　运行 {{context.runId}}　时间均相对窗口样本起点。固定后不跟随新事件。</footer>
  </main>
</template>
<style scoped>
.window-evidence{padding:var(--gap);max-width:1580px;margin:auto;overflow-wrap:anywhere}
.policy,.limit,footer{padding:10px 0;color:var(--muted)}
.policy b{color:var(--ink);margin-right:12px}
.limit{padding-left:var(--gap)}
.evidence-body{display:grid;grid-template-columns:minmax(0,1.7fr) minmax(390px,1fr);margin-top:14px;gap:14px}
.proof,.diagram{background:var(--surface);border:1px solid var(--line);border-radius:6px;min-width:0}
.proof{padding:16px 18px}
.diagram{overflow:hidden;display:flex;flex-direction:column}
.diagram :deep(.graph-surface){flex:1;height:auto;min-height:260px}
.diagram .graph-port{cursor:default}
.diagram .graph-ports{display:grid;grid-template-columns:1fr 1fr}
.diagram [data-direction=INPUT]{grid-column:1;justify-self:start}
.diagram [data-direction=OUTPUT]{grid-column:2}
.diagram :deep(.graph-node-handle){cursor:pointer}
.diagram small{display:block;margin:10px 4px 4px}
.selection{padding:12px 16px;display:flex;align-items:center;justify-content:space-between;gap:6px;flex-wrap:wrap}
.selection span{color:var(--cyan)}
.wide{grid-column:1/-1}
.steps{display:flex;gap:4px;flex-wrap:wrap;margin-bottom:14px}
.steps button{display:grid;flex:auto;gap:3px;padding:7px 5px;border-color:transparent}
.steps button[aria-pressed=true]{color:var(--cyan);background:var(--tint);border-color:var(--cyan)}
.steps span{font-size:13px}
.pending{color:var(--amber)}
footer{font-size:13px}
@media(max-width:1050px){
  .evidence-body{grid-template-columns:minmax(0,1fr)}
  .diagram{order:2}
  .proof{padding:12px}
  .steps button{font-size:13px}
}
</style>
