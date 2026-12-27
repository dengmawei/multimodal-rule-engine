<script setup>
import {computed,ref,watch} from 'vue';
import {seconds,period} from '../../shared/window-evidence.js';
import {checkForm,checkPanel,changeSet,readPanel,sampled,weighted,windowPlan} from './window-config.js';
import {firstWindow,checkThreshold} from './scenario-window.js';
import {matchesSample,previewSample} from './sample-preview.js';

const props=defineProps({
  node:Object,base:Object,proof:Object,sources:{type:Array,default:()=>[]},time:Object,
  writable:Boolean,apply:Function,locate:Function,binding:Object,model:Object,
  examples:/** @type {import('vue').PropType<Array<ReturnType<typeof import('./local-example.js').localExample>>>} */(Array)
});
const current=computed(()=>props.model??readPanel({base:props.base,node:props.node,proof:props.proof,binding:props.binding}));
const form=ref(null);
const scenario=ref(0),policy=ref('TIMELY'),step=ref(-1),processIndex=ref(0);
const scripts=computed(()=>props.model?props.examples.filter(s=>s.endMillis===form.value.windowMillis):
  current.value?.time?.timeSource==='SAMPLE'&&form.value?
  (props.binding.scripts??[]).filter(s=>matchesSample(props.binding,form.value,s)):[]);
const script=computed(()=>scripts.value[scenario.value]);
const steps=computed(()=>script.value?.steps??[]);
const trusted=computed(()=>props.time?.sources?.find(s=>s.timeSource==='SAMPLE')?.trusted===true);
function reset(){
  form.value=current.value?{...current.value.form}:null;
  percent.value=!!props.model?.form.memberPercent;
  policy.value=props.model?.policy??current.value?.time?.policy??'TIMELY';
  scenario.value=0;
  step.value=-1;
  processIndex.value=0;
}
const percent=ref(false);
watch([current,()=>props.writable],reset,{immediate:true});
watch(scripts,()=>{if(!script.value)scenario.value=0;});
watch([scenario,policy,()=>form.value?.refreshMillis,()=>form.value?.windowMillis],()=>{
  step.value=-1;
  processIndex.value=0;
});
const delta=computed(()=>current.value?changeSet(form.value,current.value.form):{});
const dirty=computed(()=>Object.keys(delta.value).length>0);
const start=computed(()=>props.model?firstWindow(props.model,form.value.windowMillis):props.binding.startMillis);
const issue=computed(()=>{
  if(!props.model)return current.value&&checkPanel(form.value,current.value.time,props.binding,props.sources,props.time);
  if(!checkThreshold(form.value))return {message:'请选择台数或 1 至 100 的整数百分比。',input:null};
  return checkForm(form.value,props.binding.inputs,start.value,props.binding.anchorMillis);
});
const plan=computed(()=>!props.model&&current.value&&!dirty.value&&!issue.value&&windowPlan(props.binding,props.node));
function threshold(event){
  percent.value=event.target.value==='percent';
  form.value.memberPercent=percent.value?100:0;
  form.value.minimumMembers=percent.value?0:props.binding.inputs.length;
}
const refreshCount=computed(()=>form.value.refreshMillis?
  Math.floor((form.value.windowMillis-1)/form.value.refreshMillis):0);
const result=computed(()=>{
  if(!current.value||issue.value||!script.value||!steps.value.length)return null;
  if(!props.model&&policy.value==='STRICT'&&!trusted.value)return null;
  // 本地示例用自己的相对零点、应到设备和原有效期，不替换图中冻结的绑定。
  const scope=props.model?script.value:props.binding;
  const at=processIndex.value?scope.startMillis+form.value.refreshMillis*processIndex.value:steps.value.at(step.value);
  return previewSample(scope,form.value,script.value,policy.value,at,processIndex.value);
});
const intervals=computed(()=>[0,1,2].map(index=>{
  const startMillis=start.value+index*form.value.windowMillis;
  return period({startMillis,endMillis:startMillis+form.value.windowMillis});
}));
const fmt=value=>value==null?'无均值':Number(value.toFixed(3))+' '+props.binding.unit;
const x=time=>100*(time-script.value.startMillis)/form.value.windowMillis;
const range=computed(()=>{
  const values=result.value.rows.map(row=>row.value);
  return [Math.min(...values),Math.max(...values)];
});
function y(value){
  const [min,max]=range.value;
  return min===max?20:34-28*(value-min)/(max-min);
}
function applyChanges(){
  // 宿主持有写权、历史和服务端修订。样本切换、观察位置及演算结果永不提交。
  if(props.writable&&current.value&&!issue.value&&dirty.value)props.apply(delta.value);
}
</script>

<template>
  <section v-if="binding" class="window-panel" aria-label="窗口统计与同窗关联">
    <p v-if="!current" role="alert">当前修订尚未核实，请重新预览并核对窗口节点。</p>
    <template v-else>
      <header>
        <h3>{{binding.groupId}} · 每泵等权均值</h3>
        <span>草稿 R{{base.revision}} · {{dirty?'参数未应用':writable?'当前配置':'只读'}}</span>
      </header>
      <p class="muted">{{binding.fieldPath}} · {{binding.unit}}　关系快照 {{binding.snapshotId}}
        · 应到 {{binding.inputs?.length}} 台</p>
      <div class="columns">
        <section class="sample" aria-label="样本演算">
          <p v-if="issue" role="alert">{{issue.message}}
            <button v-if="issue.input&&locate" type="button"
              @click="locate({nodeId:node.nodeId,focusPort:issue.input.toPort})">定位输入 {{issue.input.toPort}}</button>
          </p>
          <p v-else-if="!script||!steps.length">{{model?'请选取与周期相同的双泵温度 v2 样本。':'当前取时无授权样本，仅展示配置。'}}</p>
          <template v-else>
            <header>
              <strong>样本演算 · {{script.version}}</strong>
              <span>仅作口径对照</span>
            </header>
            <p v-if="model">示例按相对时间演算，前值有效 {{seconds(script.inputs[0].validityMillis)}}。仅比较样本分支，不改变图的时间策略。</p>
            <div class="fields">
              <label>采集样本
                <select v-model="scenario">
                  <option v-for="(item,i) in scripts" :key="item.version" :value="i">{{item.title}}</option>
                </select>
              </label>
              <label>对照分支
                <select v-model="policy">
                  <option value="TIMELY">按截止已收</option>
                  <option value="STRICT" :disabled="!model&&!trusted">等可信进度</option>
                </select>
              </label>
            </div>
            <p v-if="!model&&!trusted">缺少可信进度，无法对照完整分支。</p>
            <p v-if="script.boundaries?.[policy]" class="muted">
              样本预设 · {{policy==='TIMELY'?'截止 '+seconds(script.boundaries[policy].cutoffMillis):
                '可信进度覆盖至 '+seconds(script.boundaries[policy].trustedThroughMillis)}}
              · 第 {{seconds(script.boundaries[policy].recordedAtMillis)}}接管
              · 接管序号 {{script.boundaries[policy].markerSeq}}
            </p>
            <div class="steps" role="group" aria-label="观察时刻">
              <template v-if="refreshCount">
                <button type="button" :disabled="processIndex<=1" @click="processIndex--">上一版</button>
                <button type="button" :disabled="processIndex>=refreshCount"
                  @click="processIndex++">{{processIndex?'下一版':'查看过程版'}}</button>
              </template>
              <button v-for="(at,i) in steps" :key="at" type="button"
                :aria-pressed="!processIndex&&i===(step<0?steps.length-1:step)"
                @click="processIndex=0;step=Number(i)">{{seconds(at)}}</button>
            </div>
            <template v-if="result">
              <div aria-live="polite">
                <header>
                  <output :class="{pending:result.value==null}">{{fmt(result.value)}}</output>
                  <span v-if="result.members.length">参与 {{result.participating}} / {{result.members.length}} 台</span>
                </header>
                <p>{{result.reason}}
                  <template v-if="result.revision"> · 本窗第 {{result.revision}} 版 · 截至 {{seconds(result.throughMillis)}}</template>
                </p>
              </div>
              <template v-if="result.members.length">
                <p v-if="form.method===weighted">时间未满 {{result.incomplete}} 台 · 按有效时长求均值</p>
                <p v-else>按各泵窗内样本数求均值</p>
                <p v-if="result.value!=null" class="formula">
                  ({{result.members.filter(m=>m.eligible).map(m=>Number(m.mean.toFixed(3))).join(' + ')}})
                  ÷ {{result.participating}} · 每泵等权
                </p>
              </template>
              <article v-for="member in result.members" :key="member.deviceId">
                <header>
                  <b>{{member.deviceId}} · {{fmt(member.mean)}}</b>
                  <span v-if="form.method===weighted">覆盖 {{member.covered/1000}} / {{seconds(result.duration)}}</span>
                  <span v-else>{{member.count}} 条样本</span>
                </header>
                <p v-if="!member.eligible" class="pending">未达单泵门槛，本次不参与</p>
                <svg v-if="form.method===weighted" viewBox="0 0 100 40" preserveAspectRatio="none" aria-hidden="true">
                  <template v-for="(part,i) in member.segments" :key="part.eventId">
                    <line v-if="i&&member.segments[Number(i)-1].to===part.from" :x1="x(part.from)" :x2="x(part.from)"
                      :y1="y(member.segments[Number(i)-1].value)" :y2="y(part.value)"/>
                    <line :x1="x(part.from)" :x2="x(part.to)" :y1="y(part.value)" :y2="y(part.value)"/>
                  </template>
                  <circle v-for="r in member.readings.filter(row=>row.sampledAtMillis>=script.startMillis)" :key="r.eventId"
                    :cx="x(r.sampledAtMillis)" :cy="y(r.value)" r="1.2"/>
                </svg>
                <div v-if="form.method===weighted" class="parts">
                  <span v-for="part in member.segments" :key="part.eventId">
                    {{part.from/1000}}–{{part.to/1000}} 秒 <b>{{fmt(part.value)}}</b>
                  </span>
                </div>
                <p v-else>{{member.readings.map(row=>fmt(row.value)).join('、')}}</p>
              </article>
              <details v-if="result.rows.length">
                <summary>按接管顺序核对读数</summary>
                <p v-for="row in result.rows" :key="row.eventId">
                  #{{row.seq}} {{row.deviceId}} · {{fmt(row.value)}} · 采样 {{seconds(row.sampledAtMillis)}}
                  · 接管 {{seconds(row.takenAtMillis)}} · {{row.reason}}
                </p>
              </details>
            </template>
          </template>
        </section>
        <section aria-label="窗口参数">
          <h4>固定窗口 · 左闭右开</h4>
          <p v-if="!issue" class="muted">{{intervals.join('、')}}</p>
          <p v-if="model&&!issue">采样时间 · {{model.policy==='STRICT'?'等可信进度':'按截止已收'}}
            · 首个完整窗口从 {{seconds(start)}} 开始</p>
          <template v-else>
            <p>继承前值有效期</p>
            <p v-for="item in binding.inputs" :key="item.deviceId">{{item.deviceId}} · {{seconds(item.validityMillis)}}</p>
          </template>
          <p v-if="current.time" class="muted">公共时间表单 · {{current.time.timeSource==='SAMPLE'?'采样时间':'首次接收时间'}}
            · {{current.time.policy==='STRICT'?'等可信进度':'按截止已收'}} · 等待 {{current.time.waitMillis}} 毫秒</p>
          <fieldset class="fields" :disabled="!writable">
            <label>每泵统计
              <select v-model="form.method">
                <option :value="weighted">按时长加权</option>
                <option :value="sampled">按样本平均</option>
              </select>
            </label>
            <label>周期（毫秒）<input v-model.number="form.windowMillis" type="number" min="1"></label>
            <label v-if="form.method===weighted">每泵最低覆盖（%）
              <input v-model.number="form.minimumCoveragePercent" type="number" min="0" max="100">
            </label>
            <label v-else>每泵最低样本数<input v-model.number="form.minimumSamples" type="number" min="1"></label>
            <label v-if="model">参与门槛
              <select :value="percent?'percent':'count'" @change="threshold">
                <option value="percent">按比例</option><option value="count">按台数</option>
              </select>
            </label>
            <label v-if="percent">最低参与率（%）<input v-model.number="form.memberPercent" type="number" min="1" max="100"></label>
            <label v-else>最低参与台数<input v-model.number="form.minimumMembers" type="number" min="1" :max="binding.inputs?.length"></label>
            <label>过程刷新（毫秒）<input v-model.number="form.refreshMillis" type="number" min="0"></label>
          </fieldset>
          <p class="muted">填 0 仅发最终版。刷新沿用同一窗口，更新时替换原贡献。</p>
          <div class="steps" v-if="writable">
            <button type="button" class="primary" :disabled="!dirty||!!issue" @click="applyChanges">应用窗口参数</button>
            <button type="button" :disabled="!dirty" @click="reset">恢复当前配置</button>
          </div>
          <p v-if="dirty">应用后须重新预览，旧计划和试算不能证明新配置。</p>
          <details v-else-if="plan">
            <summary>核对当前计划预览</summary>
            <p>{{plan.explanation}}</p>
            <p>所需能力 · {{plan.requiredCapabilities.join('、')}}</p>
            <p class="muted">计划指纹 · {{plan.fingerprint}}</p>
          </details>
          <p v-else-if="!model" class="muted">暂无匹配当前修订的计划预览。</p>
        </section>
      </div>
    </template>
  </section>
</template>

<style scoped>
.window-panel{container-type:inline-size;overflow-wrap:anywhere;font-variant-numeric:tabular-nums;color:var(--ink)}
header,.steps,.parts{display:flex;align-items:baseline;flex-wrap:wrap;gap:5px 12px}
header{justify-content:space-between}
h3,h4,p{margin:0 0 6px}
.columns,.fields{display:grid;gap:12px;grid-template-columns:repeat(auto-fit,minmax(min(100%,155px),1fr))}
.columns{grid-template-columns:minmax(0,1fr);margin-top:10px}
.sample .fields{grid-template-columns:minmax(0,1fr)}
@container (min-width:460px){.sample .fields{grid-template-columns:minmax(0,1.4fr) minmax(0,1fr)}}
@container (min-width:680px){.columns{grid-template-columns:minmax(0,1.4fr) minmax(0,1fr);gap:18px}}
.sample{padding:14px;background:var(--raised);border:1px solid var(--line);border-radius:6px}
article,details{border-top:1px solid var(--line);padding-top:9px;margin-top:10px}
svg{display:block;width:100%;height:48px;background:var(--surface);margin:6px 0}
line{stroke:var(--cyan);stroke-width:2;vector-effect:non-scaling-stroke}
circle{fill:var(--violet)}
.parts,header span,.muted{font-size:13px;color:var(--muted)}
.parts b{color:var(--ink)}
output{color:var(--good);font-size:24px;font-weight:600}
.pending,[role=alert]{color:var(--amber)}
.fields,.steps{margin:10px 0}
label{display:grid;gap:4px;min-width:0}
select,input{width:100%;min-width:0}
[aria-pressed=true]{background:var(--tint);border-color:var(--cyan);color:var(--cyan)}
</style>
