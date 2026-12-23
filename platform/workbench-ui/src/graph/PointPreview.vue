<script setup>
import {computed,ref,watch} from 'vue';
import PointTrial from './PointTrial.vue';
import {stages} from './temperature.js';
import guides from '../catalog/group-temperature-guide.json' with {type:'json'};
import {configForPage} from './configuration-wire.js';

const props=defineProps({draft:Object,analysis:Object,saved:Boolean,active:Boolean,api:Object,catalog:{
  type:/** @type {import('vue').PropType<{packageDigest:string,catalogGeneration:string,operatorType:string,packageVersion:string}[]>} */(Array),
  required:true
}});
const emit=defineEmits(['locate','run','trial']);

// 仅展示同一份服务端规范配置。目录只补充与摘要、类型和代次匹配的版本名称。
const preview=computed(()=>{
  try{
    const graph=props.draft.graph;
    if(graph.nodes.length!==4)return null;
    const rows=stages.map(stage=>{
      const node=graph.nodes.find(n=>n.operatorType===stage.type);
      const proof=props.analysis.nodes.find(n=>n.nodeId===node.nodeId&&n.packageDigest===node.packageDigest
        &&n.catalogGeneration===node.catalogGeneration);
      const item=props.catalog.find(i=>i.packageDigest===node.packageDigest&&i.catalogGeneration===node.catalogGeneration
        &&i.operatorType===node.operatorType)??guides[node.packageDigest];
      return {node,label:stage.label,version:item?.packageVersion,config:configForPage(proof.normalizedConfigJson)};
    });
    const [input,group,mean,output]=rows.map(row=>row.config);
    if(!input.snapshot||input.snapshot.spaceId!==props.api.space||group.groupId!==input.snapshot.groupId
      ||['spaceId','groupId','contentDigest','revision'].some(key=>group.snapshot?.[key]!==input.snapshot[key])
      ||!Array.isArray(group.members)||!Array.isArray(output.targets)
      ||mean.weight!=='EQUAL_PER_ASSET'||group.trigger!=='EACH_NEW_SAMPLE'||group.missing!=='WAIT_FOR_ALL'
      ||group.upperBound!=='EXCLUSIVE'||group.selection!=='LATEST_PER_MEMBER')return null;
    return {rows,input,group,output};
  }catch{return null;}
});

const messages={
  PUBLISHABLE:'发布检查通过，尚未发布。',STARTABLE:'启动检查通过，尚未启动。',
  MEMBERS_CHANGED:'成员范围已变化，请重新选点并保存计划后重新确认。',
  SNAPSHOT_MISMATCH:'测点绑定已变化，请重新选点并重新确认。',BINDING_MISSING:'请先补齐缺失绑定，重新确认范围。',
  SCOPE_DENIED:'Worker 失权，已阻止启动。',SDK_MISMATCH:'Worker SDK 版本不匹配。',
  CAPABILITY_MISSING:'Worker 能力不足，无法执行标出的节点。',WAITING_CAPACITY:'等待资源，空位可用后请重新检查。',
  TARGET_SCOPE_DENIED:'目标授权已失效，请核对绑定修订。',GRAPH_PLAN_CHANGED:'包版本或执行许可已变化，请重新编译。',
  GRAPH_REVISION_CONFLICT:'规则修订已变化，请重新打开。',WORKER_PREPARATION_DISABLED:'未启用 Worker，无法检查启动条件。'
};
const result=ref(null),busy=ref(false);
let ticket=0;
watch(()=>[props.analysis,props.draft,props.saved],()=>{ticket++;busy.value=false;result.value=null;});
watch(()=>props.active,active=>{
  if(active)return;
  // 取消补绑时保留本稿的成员差异。离开画布即作废在途检查和此前的启动许可。
  ticket++;
  busy.value=false;
  if(!['MEMBERS_CHANGED','SNAPSHOT_MISMATCH','BINDING_MISSING'].includes(result.value?.code))result.value=null;
});
defineExpose({recheck:()=>check('PUBLISH')});
async function check(phase){
  if(!props.active||!props.saved||busy.value)return;
  const id=++ticket;
  busy.value=true;
  result.value=null;
  try{
    const decision=await props.api.admission(phase,{graphId:props.draft.graphId,graphRevision:props.draft.revision,
      planFingerprint:props.analysis.plan.planFingerprint});
    if(id===ticket)result.value=decision;
  }catch(error){
    if(id===ticket)result.value={code:error.code||'RESULT_UNKNOWN'};
  }finally{if(id===ticket)busy.value=false;}
}
</script>

<template>
  <div v-if="preview" data-testid="point-preview" class="point-preview">
    <h3>{{preview.group.groupId}} · 分母 {{preview.group.members.length}} · 逐泵等权</h3>
    <p>{{preview.group.members.join('、')}} · 快照 R{{preview.input.snapshot.revision}}</p>
    <p>每泵取最新值，有效期 {{preview.group.validForMillis/1000}} 秒，到期即失效。全员有效时，每次新采样触发均值更新。</p>
    <p v-for="target in preview.output.targets" :key="target.id">目标 {{target.id}} · 绑定 R{{target.bindingRevision}} · {{preview.output.ruleVersion}}</p>
    <details>
      <summary>来源与算子版本</summary>
      <p>{{preview.input.sourceInstanceId}} / {{preview.input.streamId}} R{{preview.input.streamRevision}}
        · 解析 R{{preview.input.parserRevision}} · {{preview.input.fieldPath}}</p>
      <p v-for="row in preview.rows" :key="row.node.nodeId">{{row.label}} {{row.version}} · 代次 {{row.node.catalogGeneration}}
        <br><code>{{row.node.packageDigest}}</code></p>
    </details>
    <p v-if="!saved">保存此修订后可检查发布和启动条件。</p>
    <template v-else>
      <PointTrial v-if="active" :key="draft.graphId+'-'+draft.revision+'-'+analysis.plan.planFingerprint"
        :api="api" :draft="draft" :preview="preview" :fingerprint="analysis.plan.planFingerprint"
        @trial="emit('trial',$event)"/>
      <button class="secondary" :disabled="busy" @click="check('PUBLISH')">发布检查</button>
      <button class="secondary" :disabled="busy" @click="check('START')">启动检查</button>
      <div role="status">
        <p v-if="busy">正在重新核对计划与授权…</p>
        <template v-if="result">
          <p>{{messages[result.code]||'检查未通过，请核对权限或稍后重试。'}} <small>{{result.code}}</small></p>
          <p v-if="result.trafficWarning">吞吐未知，未作流量估算。</p>
          <template v-for="(label,key) in {added:'新增',removed:'移除',missing:'缺绑',bindingChanges:'绑定变化'}" :key="key">
            <p v-if="result[key]?.length">{{label}} {{result[key].join('、')}}</p>
          </template>
          <template v-for="row in preview.rows" :key="row.node.nodeId">
            <button v-if="result.nodeIds?.includes(row.node.nodeId)" class="text-button"
              @click="emit('locate',row.node)">定位{{row.label}}</button>
          </template>
          <button v-if="result.code==='STARTABLE'" class="primary" @click="emit('run')">运行此修订</button>
        </template>
      </div>
    </template>
  </div>
</template>

<style scoped>
.point-preview{overflow-wrap:anywhere}
.point-preview p{margin:.5rem 0;line-height:1.55}
.point-preview button{margin:.5rem .5rem 0 0}
.point-preview summary{cursor:pointer}
</style>
