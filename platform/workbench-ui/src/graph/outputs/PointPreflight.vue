<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {frozenPointInputs,verifyPointWrites} from '../frozen-point-inputs.js';
import {preflightPlan,reasons} from './point-dependencies.js';
import {operatorType} from './output-model.js';
import {readFailure} from '../../shared/interaction.js';
import ImpactPath from './ImpactPath.vue';

const props=defineProps({api:Object,draft:Object,active:Boolean,fingerprint:String});
const emit=defineEmits(['locate','decision']);
const pending=ref(false),notice=ref(''),report=shallowRef(null),plan=shallowRef(null);
const creates=computed(()=>plan.value?.writes.filter(w=>w.create).length);
// 加载失败时没有可信影响边。只定位当前草稿中可见的结果节点，不保留上轮写入点或其他图的路径。
const outputs=computed(()=>props.draft.graph.nodes.filter(node=>node.operatorType===operatorType));
let current;
function reset(){
  current?.abort();
  current=null;
  pending.value=false;
  report.value=plan.value=null;
  notice.value='';
  emit('decision',null);
}
watch(()=>[props.draft,props.active,props.fingerprint],reset,{flush:'sync'});
onBeforeUnmount(reset);

// 每次预检重新授权。发布侧仍要在目录锁内重新裁决，浏览器没有预留或提交接口。
async function recheck(){
  if(!props.active||pending.value||!props.fingerprint)return;
  reset();
  const task=current=new AbortController();
  const {draft,api,fingerprint}=props;
  pending.value=true;
  try{
    const [targets,inputs]=await Promise.all([api.outputTargets(),frozenPointInputs(api,draft,fingerprint,task.signal)]);
    if(task.signal.aborted)return;
    const candidate=verifyPointWrites(draft,inputs,preflightPlan(draft,targets));
    const value=await api.pointPreflight(candidate,task.signal);
    if(task.signal.aborted)return;
    report.value=value;
    plan.value=candidate;
    if(!value.issues.length)emit('decision',{draft,fingerprint,plan:candidate});
  }catch(error){
    if(task.signal.aborted)return;
    notice.value=readFailure(error)==='DENIED'?'没有测点预检权限，请核对空间授权。':
      error.message==='POINT_EVIDENCE_INCOMPLETE'?'实际输入与冻结计划不一致，请核对成员和触发端口。':
      '无法确认写权和依赖，请刷新授权目标，重新核对建点范围与保存修订。';
  }finally{if(!task.signal.aborted)pending.value=false;}
}
</script>
<template>
  <div class="preflight" aria-label="虚拟点预检" role="region">
    <header>
      <strong>写权与依赖路径 · R{{draft.revision}}</strong>
      <button :disabled="pending||!fingerprint||!active" @click="recheck">{{pending?'核对中…':'核对写权与依赖'}}</button>
    </header>
    <p v-if="!fingerprint">请先保存并取得有效计划。草稿与试算不会建点。</p>
    <div v-else-if="notice" role="alert" class="blocked">
      状态未知 · 暂停运行。{{notice}}
      <button v-for="node in outputs" :key="node.nodeId" type="button" class="text-button"
        @click="emit('locate',node.nodeId)">定位输出 {{node.nodeId}}</button>
    </div>
    <template v-else-if="report">
      <p v-if="report.issues.length" class="blocked" role="alert">阻止发布 · {{report.issues.map(code=>reasons[code]).join(' ')}}</p>
      <p v-else class="verified" role="status">预检通过 · 目录 R{{report.directoryRevision}} · 复用 {{plan.writes.length-creates}}，拟新建 {{creates}}。发布时重新检查并预留来源。</p>
      <strong v-if="report.cycle.length">{{report.cycle.some(e=>e.kind==='TRIGGER')?'触发':'依赖'}}回路 · {{report.cycle.length}} 条影响边</strong>
      <ImpactPath :edges="report.cycle.length?report.cycle:report.edges" :graph="draft.graphId" @locate="emit('locate',$event)"/>
      <details v-if="report.cycle.length"><summary>全部影响路径</summary>
        <ImpactPath :edges="report.edges" :graph="draft.graphId" @locate="emit('locate',$event)"/>
      </details>
    </template>
    <p v-else>运行前核对每个实际输入与写入点。预检不会预留来源或创建测点。</p>
  </div>
</template>
<style scoped>
.preflight{margin:.8rem 0;border-block:1px solid var(--line);padding:12px 0;overflow-wrap:anywhere}
header{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
p{margin:8px 0;color:var(--muted)}
.blocked,.verified{padding:9px 12px}
.blocked{color:var(--red);background:var(--critical)}
.verified{color:var(--good);background:var(--confirmed)}
</style>
