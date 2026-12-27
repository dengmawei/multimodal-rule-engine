<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {AssetApi} from '../../api/asset-api.js';
import {readFailure} from '../../shared/interaction.js';
import {message} from '../../assets/resource-errors.js';
import {periodPreview} from './energy-period.js';
import {boundCoverage,energyBinding,fieldsFor,labels,names,validateFields} from './energy-config.js';

const denied=ref(false);
const props=defineProps({panel:{type:Object,required:true},client:Object});
const id=computed(()=>props.panel.node.nodeId);
const meter=computed(()=>props.panel.scope.selection.kind==='METER');
const binding=computed(()=>energyBinding(props.panel));
const errors=computed(()=>props.panel.analysis?.diagnostics.filter(row=>row.severity==='ERROR')??[]);
const values=ref({}),initial=ref({}),form=ref(null),busy=ref(false);
const changed=computed(()=>Object.keys(initial.value).some(k=>values.value[k]!==initial.value[k]));
const issue=computed(()=>validateFields(values.value));
const coverage=shallowRef(null),failure=ref(''),day=ref(''),loading=ref(false);
const periods=computed(()=>coverage.value?periodPreview(coverage.value.published,day.value,'SHIFT'):[]);
let request;

// 切图、换节点和重新预检后丢弃尚未应用的表单与过期读取。授权来自本次预检，不复用保存时的结果。
watch([binding,id],()=>{
  request?.abort();
  coverage.value=null;
  denied.value=false;
  failure.value='';
  loading.value=false;
  initial.value=binding.value?fieldsFor(id.value,binding.value):{};
  values.value={...initial.value};
},{immediate:true});
onBeforeUnmount(()=>request?.abort());

async function inspect(){
  if(!binding.value||loading.value)return;
  const {base,scope,scenario}=props.panel;
  const controller=request=new AbortController();
  loading.value=true;
  failure.value='';
  coverage.value=null;
  try{
    const result=await boundCoverage(new AssetApi(props.client,base.space),scope,scenario,controller.signal);
    if(controller.signal.aborted)return;
    day.value=result.published.days[0].date;
    coverage.value=result;
  }catch(error){
    if(controller.signal.aborted)return;
    denied.value=readFailure(error)==='DENIED'||['ACCESS_DENIED','SCOPE_DENIED','SPACE_MISMATCH'].includes(error.code);
    failure.value=denied.value?'无权读取原版资源，请重新预检。':
      message(error,'无法核对原版计量范围或日历，请检查机组与预检版本。');
  }finally{
    if(!controller.signal.aborted)loading.value=false;
  }
}

async function apply(){
  const {panel}=props;
  if(!panel.writable||!binding.value||busy.value||!changed.value||failure.value||loading.value)return;
  if(issue.value){
    form.value.elements.namedItem(issue.value.key)?.focus();
    return;
  }

  busy.value=true;
  try{
    if(['shift','day'].includes(id.value)){
      // 同一次编辑提交两支路，独立保存各自截止。禁止用班报输出构造日报。
      await panel.applyBatch({shift:{delayMillis:values.value['shiftWait']},day:{delayMillis:values.value['dayWait']}});
    }else await panel.apply({...values.value});
  }finally{busy.value=false;}
}
</script>

<template>
  <section class="energy-node" aria-label="电量节点配置">
    <h3>{{meter?'表计主路径':'积分主路径'}} · {{names[id]}}</h3>
    <p>{{panel.scope.selection.groupId}} · 图修订 {{panel.base.revision}} · 编辑 {{panel.scope.editSequence}}</p>
    <template v-if="errors.length">
      <button v-for="(row,i) in errors" :key="i" class="text-button" :disabled="!row.nodeId"
        @click="panel.locate({nodeId:row.nodeId,focusPort:row.portId})">
        {{row.code}} · {{row.nodeId}} {{row.portId}} {{row.fieldPath}}
      </button>
    </template>
    <p v-if="denied" role="alert">{{failure}}</p>
    <p v-else-if="!binding" class="warning">未取得匹配的本次预检，请核对权限、包版本、连线和资源后重新预览。</p>
    <template v-else>
      <p>机组 R{{panel.scope.groupRevision}} · {{panel.scenario.points.length}} 个测点 ·
        {{panel.scenario.clocks[id]==='EVENT_TIME'?'可信事件进度':'可靠接管截止'}}</p>
      <template v-if="meter">
        <p>范围 {{panel.scope.selection.scopeId}} / V{{panel.scope.selection.scopeVersion}} · 输入 kWh · 来源已处理倍率</p>
        <p>继承日历 {{panel.scope.calendar.resourceId}} / V{{panel.scope.calendar.publishedVersion}} ·
          {{panel.scenario.periods.length}} 个时段</p>
        <button class="text-button" :disabled="loading" @click="inspect">{{loading?'读取中…':'核对机组原版覆盖'}}</button>
        <p v-if="failure" role="alert">{{failure}}</p>
        <div v-if="coverage">
          <label>生产日期 · {{coverage.published.zoneId}}
            <select v-model="day"><option v-for="d in coverage.published.days" :key="d.date">{{d.date}}</option></select>
          </label>
          <p v-for="p in periods" :key="p.start">{{p.name}}{{p.unscheduled?'（未排班）':''}} · {{p.range}}
            <span v-if="p.maintenance.length"> · 含检修</span></p>
          <p v-for="p in coverage.points" :key="p.pointId">{{p.pointId}} · {{p.objects.join('、')}} · 倍率 {{p.multiplier}}</p>
        </div>
        <p>原始区间分别进入班报和自然日报。用接管时刻判断截止，未分配只计一次，截止后确认不改定稿。</p>
      </template>
      <p v-else>输入 kW，积分终值 kWh。按固定窗口计量，不引用班次日历，不可接区间汇总或与表计相加。</p>
      <form ref="form" novalidate @submit.prevent="apply">
        <fieldset :disabled="!panel.writable||busy||loading||!!failure">
          <template v-for="(_,key) in initial" :key="key">
            <label v-if="key==='continuity'">连续性依据
              <select v-model="values[key]">
                <option value="SOURCE_PAIR">来源逐对举证</option>
                <option value="DECLARED_NO_WRAP">业务声明无回绕</option>
              </select>
            </label>
            <label v-else-if="key==='modulus'">原始模数（不回绕填 NONE）
              <input v-model="values[key]" :name="key" :aria-invalid="issue?.key===key">
            </label>
            <label v-else>{{labels[key]}}（毫秒）
              <input v-model.number="values[key]" :name="key" type="number" step="1" :aria-invalid="issue?.key===key">
            </label>
          </template>
          <small v-if="values['continuity']==='DECLARED_NO_WRAP'">须保证同代次、间隔内无回绕且换表单独标识。</small>
          <p v-if="issue" role="alert">{{issue.message}}</p>
          <button class="secondary" :disabled="!changed">应用计量参数并预检</button>
        </fieldset>
      </form>
      <details><summary>结果口径与拒接条件</summary>
        <template v-if="meter">
          <p>按表计点统计，只有完整覆盖才有完整量。没有归属时间时，已知量也为空。换表缺终值不能补零。</p>
          <p>只接连续原始区间与覆盖边界。需可靠截止和授权派生交接，拒绝累计快照、净量和重叠区间。</p>
        </template>
        <p v-else>原实测有效期跨窗不重置。零覆盖时确认部分为 0，完整量为空，不能视为零耗。缺可信事件进度时不得接入。</p>
      </details>
      <details><summary>绑定与精确包</summary>
        <p v-for="p in panel.scenario.points" :key="p.businessPointId">{{p.member}} · {{p.businessPointId}} / R{{p.bindingRevision}} · {{p.unit}}</p>
        <p v-for="n in panel.graph.nodes" :key="n.nodeId">{{names[n.nodeId]}} · 代次 {{n.catalogGeneration}} · {{n.packageDigest}}</p>
      </details>
      <small>PARTIAL 仅供配置核对，不能据此试算或运行。</small>
    </template>
  </section>
</template>

<style scoped>
.energy-node{font-size:13px;border-block:1px solid var(--line);margin:10px 0;padding:9px 0;overflow-wrap:anywhere}
.energy-node h3{margin:0;color:var(--cyan)}
.energy-node p,.energy-node details,.energy-node button{margin:6px 0}
.energy-node .warning,.energy-node [role=alert]{color:var(--amber)}
.energy-node [aria-invalid=true]{border-color:var(--red)}
.energy-node small{color:var(--muted)}
</style>
