<script setup>
import {computed,ref,shallowRef,watch} from 'vue';
import {scenarios,managedSource} from './scenario-plan.js';
import {configForPage} from './configuration-wire.js';

const props=defineProps({state:Object,api:Object,
  packages:{type:/** @type {import('vue').PropType<Array<{operatorType:string,packageDigest:string,catalogGeneration:string,packageVersion:string}>>} */(Array),required:true},
  directory:{type:/** @type {import('vue').PropType<Array<{graphId:string,title:string,revision:string,analysisState:string}>>} */(Array),required:true},
  more:Boolean,listing:Boolean,writable:Boolean,busy:Boolean});
const emit=defineEmits(['generate','policy','locate','patch','more']);
const draft=computed(()=>props.state.draft);
const plan=computed(()=>draft.value.editor.scenarioPlan);
const projection=computed(()=>props.state.analysisCurrent?props.state.scenario:null);
const open=ref(false),forms=shallowRef(null),loading=ref(false),failure=ref('');
const kind=ref('WINDOW'),group=ref(''),roles=ref({}),pins=ref({}),snapshot=ref(''),scope=ref(''),version=ref('');
const form=computed(()=>forms.value?.[kind.value]);
const types=computed(()=>[...new Set(form.value?.nodes.map(n=>n.operatorType)??[])]);
const choices=type=>props.packages.filter(item=>item.operatorType===type);
const key=item=>item.packageDigest+'/'+item.catalogGeneration;
const picked=type=>choices(type).find(item=>key(item)===pins.value[type]);
const multi=computed(()=>['PRESSURE','REALTIME'].includes(kind.value));
const meter=computed(()=>kind.value==='METER');
const blocked=computed(()=>!props.writable||props.busy||props.state.pending||props.state.saving||props.state.conflict);
const attachment=computed(()=>draft.value.graph.nodes.some(n=>managedSource(plan.value,n)));
const templates=computed(()=>props.directory.filter(row=>row.graphId!==draft.value.graphId&&row.revision!=='0'&&row.analysisState==='PARTIAL'));
const templateId=ref(''),templateError=ref(''),reference=shallowRef(null);
const templateKey=row=>row.graphId+'/'+row.revision;
const selectedTemplate=computed(()=>templates.value.find(row=>templateKey(row)===templateId.value));
const ready=computed(()=>!!form.value&&types.value.every(picked)&&!!group.value&&
  Object.keys(form.value.roles).every(role=>roles.value[role])&&(!meter.value||!!scope.value&&!!version.value)&&
  (!multi.value||!!snapshot.value)&&(!templateId.value||!!reference.value&&reference.value.group!==group.value));
const timing=computed(()=>{
  if(!plan.value)return [];
  const fields=[];
  for(const node of draft.value.graph.nodes){
    const id=node.nodeId;
    let c;
    try{c=configForPage(node.configJson);}catch{continue;}
    // 仅为场景原算子开放其真实参数。多角色时效分别保留，班次和自然日可使用不同等待值。
    if(node.operatorType==='asset.associate'&&Array.isArray(c.roles)){
      c.roles.forEach((role,index)=>fields.push({id,label:role.id+' 时效',value:role.ageMs,min:1,max:2147483647,
        patch:value=>({roles:c.roles.map((r,i)=>i===index?{...r,ageMs:value}:r)})}));
    }
    if(node.operatorType==='relation.group')fields.push({id,label:'成员时效',value:c.ageMs,min:1,max:2147483647,
      patch:value=>({ageMs:value})});
    if(node.operatorType==='gewu.industrial.interval-report')fields.push({id,label:(id==='shift'?'班次':'自然日')+'等待',
      value:c.delayMillis,min:0,max:86400000,patch:value=>({delayMillis:value})});
    if(node.operatorType==='gewu.industrial.power-integral')fields.push({id,label:'功率时效',value:c.validForMillis,
      min:1,max:86400000,patch:value=>({validForMillis:value})});
  }
  return fields;
});
function duration(row,event){
  const value=event.target.valueAsNumber;
  event.target.value=row.value;
  if(value!==row.value&&Number.isSafeInteger(value)&&value>=row.min&&value<=row.max)
    emit('patch',{[row.id]:row.patch(value)});
}

const policies=computed(()=>{
  if(!plan.value)return [];
  return draft.value.graph.nodes.flatMap(node=>{
    try{
      const {policy,window,delayMillis}=configForPage(node.configJson);
      return policy?[{node,policy,source:window?.timeSource,delayMillis}]:[];
    }catch{return [];}
  });
});

// 现场引用只属于当前组。即使改回原机组也要求重新填写，不能从上一次输入恢复授权快照。
function clearBindings(){
  roles.value=Object.fromEntries(Object.keys(form.value?.roles??{}).map(role=>[role,'']));
  snapshot.value='';scope.value='';version.value='';
}
watch(group,(_,before)=>{if(before)clearBindings();},{flush:'sync'});

function reset(){
  const previous=plan.value?.selection;
  const base=previous?.kind===kind.value?previous:null;
  group.value=previous?.groupId??'';
  roles.value=Object.fromEntries(Object.keys(form.value?.roles??{}).map(role=>[role,base?.roles[role]??role]));
  snapshot.value=base?.snapshotDigest??'';scope.value=base?.scopeId??'';version.value=base?.scopeVersion??'';
  pins.value={};
  for(const type of types.value){
    const items=choices(type);
    if(items.length===1)pins.value[type]=key(items[0]);
  }
}
watch(kind,()=>{templateId.value='';reset();});
watch([draft,()=>props.writable],()=>{open.value=false;templateId.value='';});

// 新图只引用同空间已保存的精确修订。回读仅用于核对场景，参数重建、资产授权和目标清空均由工作台执行。
watch([templateId,selectedTemplate],async([id,row],_,onCleanup)=>{
  let current=true;
  onCleanup(()=>{current=false;});
  reference.value=null;templateError.value='';
  if(!id){reset();return;}
  group.value='';clearBindings();
  if(!row){templateError.value='目录中的原规则已变化，请重新选择。';return;}
  const {graphId,revision}=row;
  try{
    const saved=await props.api.get(graphId,revision);
    if(!current)return;
    const selection=saved.editor.scenarioPlan?.selection;
    if(saved.analysis.status!=='PARTIAL'||selection?.kind!==kind.value){
      templateError.value='请选择与当前业务场景一致的已保存规则。';return;
    }
    reference.value={graphId,revision,group:selection.groupId};
  }catch(error){
    if(current)templateError.value=error.status===403?'无权读取所选规则。':'无法核对原规则修订，请重新选择。';
  }
});
async function toggle(){
  open.value=!open.value;
  templateId.value='';
  if(!open.value)return;
  kind.value=plan.value?.selection.kind??'WINDOW';
  failure.value='';loading.value=true;
  try{forms.value=await props.api.scenarioForms();reset();}
  catch(error){failure.value=error.code??'场景目录不可用';forms.value=null;}
  finally{loading.value=false;}
}

function generate(){
  if(blocked.value||props.state.dirty||!ready.value)return;
  const packages=Object.fromEntries(types.value.map(type=>{
    const {packageDigest,catalogGeneration}=picked(type);
    return [type,{packageDigest,catalogGeneration}];
  }));
  const {graphId,revision,title}=draft.value;
  emit('generate',{expectedRevision:revision,saveId:crypto.randomUUID(),title,packages,
    template:plan.value?.selection.kind===kind.value?{graphId,revision}:
      reference.value?{graphId:reference.value.graphId,revision:reference.value.revision}:null,
    selection:{kind:kind.value,groupId:group.value,roles:{...roles.value},snapshotDigest:multi.value?snapshot.value:null,
      scopeId:meter.value?scope.value:null,scopeVersion:meter.value?version.value:null}});
}
</script>

<template>
  <section class="scenario" aria-label="场景建图与预检">
    <div class="line">
      <strong>{{plan?scenarios[plan.selection.kind]+' · '+plan.selection.groupId:'按场景建图'}}</strong>
      <span v-if="plan">修订 {{draft.revision}} · 编辑 {{plan.editSequence}}</span>
      <span v-if="plan" role="status">{{projection?.status==='PRECHECKED'?'预检通过 · PRECHECKED':
        projection?'预检受阻 · BLOCKED':writable?'等待本次预检':'只读 · 未获取本次授权'}}</span>
      <button v-if="writable" class="text-button" :disabled="loading||busy" :aria-expanded="open" @click="toggle">
        {{open?'收起场景表单':plan?'换组或重建':'选择场景'}}</button>
      <span v-if="busy">正在核对绑定和时间能力…</span>
    </div>
    <p v-if="plan" class="warning">
      {{(state.analysisCurrent||!state.dirty)&&state.analysis?.status==='PARTIAL'?'PARTIAL · ':''}}
      <template v-if="attachment&&plan.selection.kind==='WINDOW'">不可正式运行。工作台已附来源节点，隔离试算需单独核验计划和授权。</template>
      <template v-else-if="attachment&&plan.selection.kind==='ALARM'">已附工作台来源和计数审计终端。保存后请在隔离试算视图核验整图计划与授权。不可正式运行。</template>
      <template v-else-if="attachment&&plan.selection.kind==='METER'">已附表底来源和两个审计终端。保存后可单独申请隔离试算，班次与自然日分别核验截止。不可正式运行。</template>
      <template v-else-if="attachment">已附工作台来源和审计终端，预检不授予整图试算或运行权限。</template>
      <template v-else>不可试算或运行。尚缺受信来源包、目标、分区及恢复额度的执行证明。</template>
      <template v-if="!attachment&&plan.selection.kind==='ALARM'">缺少受信来源，当前草稿不支持完整告警计数链试算。</template>
    </p>
    <template v-if="open">
      <p v-if="failure" role="alert">{{failure}}</p>
      <form v-if="forms&&!loading" aria-label="场景表单" @submit.prevent="generate">
        <p v-if="state.dirty">先保存草稿再更换场景或机组。</p>
        <p v-else-if="draft.graph.nodes.length">生成后替换画布并清空布局与目标。同场景沿用原修订参数，可撤销。要保留原图，请新建规则后选择参数模板。</p>
        <p v-if="templateError" role="alert">{{templateError}}</p>
        <p v-else-if="reference">原组 {{reference.group}} · 修订 {{reference.revision}}。只沿用场景参数，请为新组重新填写点码、范围并配置结果目标。</p>
        <p v-else-if="templateId" role="status">正在核对原规则修订…</p>
        <fieldset :disabled="!!blocked||state.dirty">
          <label>业务场景<select v-model="kind"><option v-for="(_,id) in forms" :key="id" :value="id">{{scenarios[id]}}</option></select></label>
          <template v-if="!plan">
            <label>参数模板<select v-model="templateId">
              <option value="">使用内置参数</option>
              <option v-for="row in templates" :key="templateKey(row)" :value="templateKey(row)">{{row.title}} · {{row.graphId}} · R{{row.revision}}</option>
            </select></label>
            <button v-if="more" type="button" class="text-button" :disabled="listing" @click="emit('more')">加载更多规则</button>
          </template>
          <label>机组 ID<input required v-model.trim="group" maxlength="128"></label>
          <small v-if="reference&&group===reference.group" class="warning">请选择与原组不同的机组。</small>
          <label v-for="(unit,role) in form?.roles" :key="role">{{role}} 点码 · {{unit}}
            <input required v-model.trim="roles[role]" maxlength="128"></label>
          <label v-if="multi">授权快照摘要<input required v-model.trim="snapshot" pattern="sha256:[0-9a-f]{64}"></label>
          <template v-if="meter">
            <label>表计范围<input required v-model.trim="scope"></label>
            <label>范围版本<input required v-model.trim="version" pattern="0|[1-9][0-9]*"></label>
          </template>
          <label v-for="type in types" :key="type">{{type}}
            <select v-model="pins[type]" required :title="picked(type)?.packageDigest">
              <option v-for="item in choices(type)" :key="key(item)" :value="key(item)">
                v{{item.packageVersion}} · 代次 {{item.catalogGeneration}} · {{item.packageDigest.slice(7,19)}}
              </option>
            </select>
            <small v-if="!choices(type).length" class="warning">未加载可用包，请检查目录及权限。</small>
          </label>
          <button class="secondary" :disabled="!ready">{{draft.graph.nodes.length?'替换画布并预检':'生成并预检'}}</button>
        </fieldset>
      </form>
    </template>
    <fieldset v-if="timing.length" :disabled="!!blocked||!projection" aria-label="时效与等待">
      <label v-for="row in timing" :key="row.id+row.label">{{row.label}}（毫秒）
        <input type="number" step="1" :min="row.min" :max="row.max" :value="row.value" @change="duration(row,$event)">
      </label>
    </fieldset>
    <div v-if="policies.length" class="line">
      <button v-for="row in policies" :key="row.node.nodeId" class="text-button" @click="emit('locate',row.node)">
        {{row.node.nodeId}} · {{row.policy==='STRICT'?'完整':row.policy==='TIMELY'?'及时':row.policy}}
        {{row.source==='SAMPLE'?'采样时间':row.source}} {{row.delayMillis!=null?'等待 '+row.delayMillis+' ms':''}}
        {{projection?.clocks[row.node.nodeId]}}
      </button>
      <button v-if="plan.selection.kind==='WINDOW'&&writable&&policies.length===2" class="secondary"
        :disabled="!!blocked||!projection" @click="emit('policy',policies.every(r=>r.policy==='STRICT')?'TIMELY':'STRICT')">
        {{policies.every(r=>r.policy==='STRICT')?'切换为及时策略':'核对可信进度并应用完整策略'}}
      </button>
    </div>
    <details v-if="projection">
      <summary>机组 R{{projection.groupRevision}} · {{projection.members.length}} 个成员 · {{projection.points.length}} 项绑定与时间能力</summary>
      <div v-for="point in projection.points" :key="point.member+'/'+point.role" class="line">
        <strong>{{point.member}} / {{point.role}}</strong>
        <span>{{point.businessPointId}} · R{{point.bindingRevision}}</span>
        <span>{{point.deviceId}} / {{point.fieldPath}} · {{point.type}} {{point.unit}}</span>
      </div>
      <p>本次能力 · {{projection.capabilities.join('、')||'未确认'}}</p>
      <p v-if="projection.calendar">日历 {{projection.calendar.resourceId}} · R{{projection.calendar.publishedVersion}}</p>
      <p v-if="projection.fingerprint">预检摘要 · {{projection.fingerprint}}</p>
    </details>
  </section>
</template>

<style scoped>
.scenario{margin:0 0 12px;padding:10px 14px;border:1px solid var(--line);border-radius:7px;background:var(--surface);font-size:14px;overflow-wrap:anywhere}
.line,fieldset{display:flex;align-items:center;gap:8px 16px;flex-wrap:wrap}
fieldset{border:none;padding:6px 0;align-items:end}
label{display:grid;gap:5px;max-width:100%;min-width:0}
select,input{min-width:0;max-width:100%}
.warning,[role=alert]{color:#98531a}
p,details{margin:7px 0 0}
summary{cursor:pointer}
</style>
