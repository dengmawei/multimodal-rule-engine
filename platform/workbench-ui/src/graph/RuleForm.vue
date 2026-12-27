<script setup>
import {computed,ref,shallowRef,watch} from 'vue';
import {draftRevision,fieldChange,ruleFields} from './form-model.js';
import {templateCheck,verdictLabel} from './trial-report.js';

const props=defineProps({space:String,state:Object,writable:Boolean,titleOf:Function,exactPackage:Function,selected:String,view:String});
const emit=defineEmits(['configure','locate','field-change']);
const open=ref(false),summary=shallowRef(null);
const draft=computed(()=>props.state.draft);
const base=computed(()=>draftRevision(props.space,props.state));
const analysis=computed(()=>props.state.analysisCurrent?props.state.analysis:null);
const rows=computed(()=>ruleFields(draft.value.graph,analysis.value));
const names=computed(()=>new Map(rows.value.map(row=>[row.node.nodeId,props.titleOf(row.node)])));
const roles={SOURCE:'来源',OPERATOR:'计算',SINK:'输出'};
const reason=computed(()=>templateCheck(props.space,props.state,summary.value));
const stale=computed(()=>summary.value&&(props.state.dirty||props.state.conflict||!analysis.value||
  summary.value.localRevision!==base.value.localRevision||summary.value.graphRevision!==base.value.revision||
  summary.value.planFingerprint!==analysis.value.plan?.planFingerprint));

watch(()=>draft.value.graphId,()=>{summary.value=null;});
watch([()=>draft.value.graphId,()=>props.view],()=>{open.value=props.view==='business';},{immediate:true});
function record(value){
  if(!value){summary.value=null;return;}
  if(value.rechecking){
    if(summary.value?.sessionId===value.rechecking)summary.value=null;
    return;
  }
  if(value.space!==props.space||value.graphId!==draft.value.graphId||value.graphRevision!==draft.value.revision||
    value.planFingerprint!==analysis.value?.plan?.planFingerprint||props.state.dirty||props.state.conflict)return;
  summary.value={...value,localRevision:base.value.localRevision};
}
defineExpose({record});

function validity(row,event){
  const seconds=event.target.valueAsNumber;
  if(!Number.isSafeInteger(seconds)||seconds<0||!Number.isSafeInteger(seconds*1000)){
    event.target.value=row.seconds;
    return;
  }
  emit('field-change',fieldChange(base.value,row.node,'validForMillis',seconds*1000));
}
</script>

<template>
  <section class="rule-form" aria-label="业务配置与试算">
    <div class="bar">
      <button class="text-button" :aria-expanded="open" @click="open=!open">{{open?'收起业务配置':'业务配置'}}</button>
      <span>修订 {{base.revision}} · 本地 {{base.localRevision}}</span>
      <span v-if="summary" role="status" :class="{warning:stale||summary.status!=='PASSED'}">
        R{{summary.graphRevision}} {{summary.selectedNodeId?'节点 '+summary.selectedNodeId:'整图'}} ·
        {{stale?'报告已失效，请重新试算':verdictLabel[summary.status]}}
      </span>
      <span v-else>尚未试算</span>
      <a v-if="state.analysis" href="#plan-diagnostics">查看计划与诊断</a>
    </div>
    <template v-if="open">
      <p v-if="!rows.length">请先从画布添加算子或套用场景模板。</p>
      <div v-for="row in rows" :key="row.node.nodeId" class="rule-line" :class="{chosen:selected===row.node.nodeId}">
        <div>
          <strong>{{titleOf(row.node)}}</strong>
          <small>{{row.stage?(roles[row.stage.role]||row.stage.role)+' · '+row.stage.stageId:'待规划'}} · {{row.node.nodeId}}</small>
        </div>
        <div>
          <span>{{row.info.join(' · ')||'按算子声明配置'}}</span>
          <small>{{row.proof?'当前修订解析值':'草稿值，待重新校验'}}</small>
          <small v-if="!analysis&&state.review.has(row.node.nodeId)" class="warning">待重检</small>
          <small v-for="edge in row.incoming" :key="edge.edgeId">
            {{names.get(edge.from.nodeId)}} / {{edge.from.portId}} → {{edge.to.portId}}
          </small>
          <small v-if="row.downstream.length">影响 {{row.downstream.map(edge=>names.get(edge.to.nodeId)).join('、')}}</small>
        </div>
        <label v-if="row.seconds!=null">采样时效（秒）
          <input type="number" min="0" step="1" :value="row.seconds"
            :disabled="!writable||state.pending||!!state.saving||state.conflict" @change="validity(row,$event)">
        </label>
        <div class="links">
          <button class="text-button" :disabled="!writable||!exactPackage(row.node)||state.conflict"
            @click="emit('configure',row.node)">编辑{{titleOf(row.node)}}</button>
          <button class="text-button" :aria-label="'画布定位 '+titleOf(row.node)" @click="emit('locate',row.node)">定位</button>
        </div>
      </div>
      <details>
        <summary>本页试算核对 · {{reason||'本修订整图样本已核对'}}</summary>
        <p v-if="summary?.sessionId">隔离会话 {{summary.sessionId}} · 样本摘要 {{summary.fixtureDigest}}</p>
        <p>保留算子图、输入角色、显式开放参数与结果要求。仅可选用重新确认的脱敏样本。</p>
        <p>移除设备实例、具体绑定、写入权、地址、凭据、现场数据与运行上下文。</p>
        <p>另存模板时，服务端会重新核对同修订的整图报告、脱敏声明、重建能力和作者权限。</p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.rule-form{background:var(--surface);border:1px solid var(--line);border-radius:7px;margin-bottom:12px;font-size:14px;overflow-wrap:anywhere}
.bar,.links{display:flex;align-items:center;gap:8px 16px;flex-wrap:wrap}
.bar{padding:8px 16px;color:var(--muted);font-variant-numeric:tabular-nums}
.bar a{margin-left:auto;color:var(--cyan)}
.rule-line,details{border-top:1px solid var(--line);padding:12px 16px}
.rule-line{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,2fr) 125px minmax(0,1fr);gap:12px;align-items:center}
.chosen{background:var(--raised);box-shadow:inset 3px 0 var(--cyan)}
.links{grid-column:4;justify-content:end}
small{display:block;color:var(--muted);margin-top:4px;font-size:13px}
input{width:100%}
summary{cursor:pointer;font-weight:600}
.warning{color:var(--amber)}
.rule-form>p{padding:0 16px}
@media(max-width:820px){.rule-line{grid-template-columns:1fr 1fr}.links{grid-column:auto;justify-content:start}.bar a{margin-left:0}}
@media(max-width:480px){.rule-line{grid-template-columns:minmax(0,1fr)}}
</style>
