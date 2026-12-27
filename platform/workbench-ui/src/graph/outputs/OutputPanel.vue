<script setup>
import {computed} from 'vue';
import {period as timeRange} from '../../shared/window-evidence.js';
import PointScopePicker from './PointScopePicker.vue';
import PublicationSettings from './PublicationSettings.vue';
import {confirmations,defaultPublication,publicationProfile,retentionLabels,roles,stages} from './publication.js';
import {pointIntent} from './point-scope.js';
import {changePolicy,configure,draftPatch,policies,reviewOutputs} from './output-model.js';
import {previewOutput} from './output-preview.js';

const props = defineProps({context:{type:Object,required:true}, selected:String, writable:Boolean, sample:Object});
const emit = defineEmits(['select','change']);
const review = computed(() => reviewOutputs(props.context));
const rows = computed(() => review.value.rows.map(row => ({...row,preview:previewOutput(row,props.sample)})));
const current = computed(() => rows.value.find(row => row.node.nodeId === props.selected));
const config = computed(() => current.value?.config);
const period = computed(() => current.value?.preview?.currentPeriod);
const completeness = {VERIFIED:'完整',PARTIAL:'部分',UNAVAILABLE:'不可用',AS_RECEIVED:'截止已收'};
const blocked = computed(() => rows.value.filter(row => row.issues.length).length);
const enabled = computed(() => props.writable && !!current.value?.source.fields.length && !!current.value.source.structure);

const valueOfInput = event => event.target.value;
const isChecked = event => event.target.checked;
function update(value, intent = current.value.intent, profile = current.value.profile) {
  if (enabled.value) emit('change',draftPatch(props.context,{...current.value,profile},value,intent));
}
function choose(id) {
  const target = review.value.targets.find(t => t.id === id);
  if (!target) return;
  const {source,node} = current.value;
  const value = configure(source,target,props.context.ruleVersion);
  let profile;
  try {
    profile = publicationProfile(source,node,target);
  } catch { /* 暂存选择并由逐项检查指出能力缺口，不能应用到画布。 */ }
  update(profile ? {...value,publication:defaultPublication(profile)} : value,
    target.candidates ? pointIntent(target,[],[]) : null,profile);
}
function mapField(name, source) {
  update({...config.value, fields:config.value.fields.map(f => f.name === name ? {...f,source} : f)});
}
function compare(name) {
  const checked = config.value.compare ?? [];
  update({...config.value,compare:checked.includes(name) ? checked.filter(v => v !== name) : [...checked,name]});
}
</script>

<template>
  <section class="outputs" aria-label="结果输出配置">
    <header>
      <div>
        <small>{{context.graphId}} · {{writable ? '草稿' : '只读'}} R{{context.revision}} · {{context.objectId}}</small>
        <h2>结果输出 <span>{{rows.length}} 个目标</span></h2>
      </div>
      <strong role="status" :class="{warning:blocked}">
        {{blocked ? '阻止发布 · '+blocked+' 个目标待修复' : '本地未发现冲突 · 待正式预检'}}
      </strong>
    </header>
    <p v-if="sample" class="sample">离线样本 · {{sample.label}} · 不建点、不发送 HTTP，模拟次数不代表回执</p>
    <div class="layout">
      <nav aria-label="规则目标">
        <button v-for="row in rows" :key="row.node.nodeId" type="button"
          :aria-pressed="row===current" @click="emit('select',row.node.nodeId)">
          <span>{{row.target?.label || '选择目标'}}
            <small v-if="row.target">{{row.target.id}} · 绑定 R{{row.config?.bindingRevision}}</small>
            <small><template v-if="!row.target || row.issues.length">{{row.node.nodeId}} · </template>{{policies[row.config?.publish]}}
              <template v-if="row.config?.publish==='PERIODIC'"> {{row.config.periodMillis}} ms</template>
            </small>
            <small v-if="row.target && row.config?.publication">{{stages[row.config.publication.stage]}} ·
              {{retentionLabels[row.config.publication.retention]}}</small>
          </span>
          <b v-if="row.issues.length" class="warning">待修复</b>
          <b v-else-if="row.preview?.unavailable">待核对</b>
          <b v-else-if="row.preview">{{row.preview.messages.length}} 次</b>
        </button>
      </nav>
      <template v-if="current">
        <div class="editor">
          <h3>{{current.target?.kind==='POINT' ? '虚拟测点' : current.target?.kind || '结果节点'}} · {{current.target?.id || selected}}</h3>
          <fieldset :disabled="!enabled">
            <label>授权目标
              <select :value="current.target?.id ?? ''" @change="choose(valueOfInput($event))">
                <option value="" disabled>请选择目标</option>
                <option v-for="target in review.targets" :key="target.id" :value="target.id">
                  {{target.label}} · {{target.id}} · R{{target.bindingRevision}}
                </option>
              </select>
            </label>
            <button v-if="current.target && current.issues.length" type="button" @click="choose(current.target.id)">按当前目标重置映射和策略</button>
            <template v-if="config && current.target && !current.staleSource && config.bindingRevision===current.target.bindingRevision">
              <h3>必填映射 <small>{{current.source.nodeId}} / {{current.source.portId}}</small></h3>
              <label v-for="field in config.fields" :key="field.name">
                {{field.name}} · {{field.spec.type}} {{field.spec.unit}}
                <select :aria-label="'映射 '+field.name" :value="field.source" @change="mapField(field.name,valueOfInput($event))">
                  <option value="">未映射</option>
                  <option v-if="field.source && !current.source.fields.some(f => f.path===field.source)"
                    :value="field.source" disabled>{{field.source}} · 已失效</option>
                  <option v-for="source in current.source.fields" :key="source.path" :value="source.path"
                    :disabled="!!current.profile && !Object.hasOwn(current.profile.roles,source.path)">
                    {{current.profile ? (roles[current.profile.roles[source.path]] || '范围外')+' · ' : ''}}{{source.path}} · {{source.type}} {{source.unit}}
                  </option>
                </select>
              </label>
              <PublicationSettings v-if="current.profile" :profile="current.profile" :config="config"
                @change="update({...config,publication:$event})"/>
              <template v-if="current.target.kind==='HTTP'">
                <label>发布策略
                  <select :value="config.publish" @change="update(changePolicy(config,valueOfInput($event)))">
                    <option v-for="(label,key) in policies" :key="key" :value="key"
                      :disabled="key!=='EVERY_RESULT' && ['METER','ALARM'].includes(current.profile?.usage)">{{label}}</option>
                  </select>
                </label>
                <fieldset v-if="config.publish==='ON_CHANGE'">
                  <legend>比较业务字段</legend>
                  <label v-for="field in config.fields" :key="field.name" class="check">
                    <input type="checkbox" :checked="config.compare?.includes(field.name)"
                      @change="compare(field.name)">{{field.name}}
                  </label>
                </fieldset>
                <template v-if="config.publish==='PERIODIC'">
                  <label>周期（毫秒）
                    <input type="number" min="1" step="1" :value="config.periodMillis"
                      @change="update({...config,periodMillis:Number(valueOfInput($event))})">
                  </label>
                  <label class="check"><input type="checkbox" :checked="config.repeat!==false"
                    @change="update({...config,repeat:isChecked($event)})">无新值时重发最近有效结果</label>
                  <small>首值前及明确失效后不发送，保留原时间。</small>
                </template>
                <p v-if="current.target.acceptsMembers">最多 {{current.target.maxMembers}} 名成员 · {{current.target.maxBytes}} 字节 · 最短间隔 {{current.target.minIntervalMillis}} ms</p>
              </template>
              <p v-else>每次有效结果都更新，同值新采样保留。HTTP 策略仅作用于对应目标。</p>
            </template>
          </fieldset>
          <PointScopePicker v-if="current.scope && config && !current.staleSource" :target="current.target" :intent="current.intent"
            :writable="enabled" @change="update(config,$event)"/>
        </div>
        <aside :key="selected">
          <h3>目标检查</h3>
          <small>输出节点 · {{selected}}</small>
          <div v-if="current.issues.length" role="alert" class="warning">
            <p v-for="(issue,i) in current.issues" :key="i">{{issue}}</p>
          </div>
          <template v-else>
            <p>已授权 {{current.target.id}} · 绑定 R{{config.bindingRevision}}</p>
            <p>已映射 {{config.fields.length}} 个必填字段 · {{current.source.nodeId}} / {{current.source.portId}}</p>
            <p v-if="current.profile">确认依据 · {{confirmations[current.profile.confirmation]}}</p>
            <p v-else>沿用原包策略，未声明阶段与可靠性选项。</p>
            <p v-if="current.scope">候选范围待正式发布时复核，当前未取得写权。</p>
            <p v-else-if="current.preview?.unavailable" class="warning">{{current.preview.skipped[0]}}</p>
            <template v-else-if="current.preview">
              <div v-if="period" class="period" :class="{warning:period.reason}">
                <strong v-if="period.period">{{period.period.resultKey}} · R{{period.period.resultRevision}} ·
                  {{period.period.stage==='FINAL'?'定稿':'过程'}} · {{completeness[period.period.completeness]}}</strong>
                <small v-if="period.period"> {{timeRange(period.period)}}</small>
                <p v-if="period.reason">{{period.reason}}</p>
                <p v-else v-for="field in config.fields" :key="field.name">
                  {{roles[current.profile.roles[field.source]]}} · {{period.fields[field.name]}} {{field.spec.unit}}
                </p>
                <small v-if="period.reason && current.preview.messages.length">上次拟发布 · 原时间 {{current.preview.messages.at(-1).eventTime.epochSeconds}} s</small>
              </div>
              <h3>{{config.kind==='POINT' ? '拟更新' : '拟发送'}} {{current.preview.messages.length}} 次</h3>
              <small v-if="config.publication && config.kind==='HTTP'">按应发结果计数，覆盖与合批由交付侧确认。</small>
              <details v-if="current.preview.skipped.length">
                <summary>跳过 {{current.preview.skipped.length}} 次</summary>
                <p v-for="(reason,i) in current.preview.skipped.slice(0,10)" :key="i" class="warning">{{reason}}</p>
                <small v-if="current.preview.skipped.length>10">仅展示前 10 条跳过原因</small>
              </details>
              <details v-for="(body,i) in current.preview.messages.slice(0,10)" :key="body.outputId+'-'+i" :open="!period && i===0">
                <summary>
                  <span v-if="body.period">{{body.period.resultKey}} · R{{body.period.resultRevision}} · </span>
                  <span v-if="body.plannedAt">计划 {{body.plannedAt/1000}} s · </span>
                  原时间 {{body.eventTime.epochSeconds}} s · {{body.outputId}}
                </summary>
                <pre>{{JSON.stringify(body,null,2)}}</pre>
              </details>
              <small v-if="current.preview.messages.length>10">仅展示前 10 条模拟报文</small>
            </template>
            <small v-else>暂无匹配的脱敏样本，预计发布量未知。</small>
          </template>
        </aside>
      </template>
      <p v-else>请选择结果节点。</p>
    </div>
  </section>
</template>

<style scoped>
.outputs{container-type:inline-size;background:var(--surface);color:var(--ink);overflow-wrap:anywhere}
header,.layout,nav button{display:flex;justify-content:space-between;align-items:center;gap:12px}
header{padding:20px;flex-wrap:wrap}
header strong,nav b{color:var(--good);font-size:14px}
h2{margin:2px 0 0;font-size:22px}
h2 span,small{color:var(--muted);font-weight:400;font-size:13px}
h3{font-size:16px}
.sample,.warning{background:var(--warning);color:var(--amber);padding:10px 16px;margin:0}
.layout{display:grid;grid-template-columns:minmax(200px,23%) minmax(0,1fr) minmax(0,34%);align-items:start;gap:0;border-top:1px solid var(--line)}
nav,.editor,aside{padding:20px;min-width:0}
nav{padding:12px}
nav button{width:100%;text-align:left;padding:12px 10px;background:transparent;border:1px solid transparent}
nav button[aria-pressed=true]{background:var(--tint);border-color:var(--cyan);color:var(--cyan)}
nav small{display:block;margin-top:4px}
nav span{min-width:0}
.period{background:var(--raised);padding:12px;margin-bottom:12px}
.period p{margin:5px 0}
.period small{color:inherit;display:block;margin-top:4px}
nav b{white-space:nowrap;padding:0}
.warning{background:var(--critical);color:var(--red)}
.warning p:last-child{margin-bottom:0}
.editor{border-inline:1px solid var(--line)}
fieldset{min-width:0}
label{display:block;margin:0 0 14px}
select,input[type=number]{display:block;width:100%;margin-top:5px}
fieldset>button{margin-bottom:14px}
.check{display:inline-flex;gap:6px;align-items:center;margin-right:16px}
summary{cursor:pointer;padding-block:8px;color:var(--cyan);border-top:1px solid var(--line)}
pre{white-space:pre-wrap;background:var(--raised);padding:12px;font-size:13px;margin:0 0 10px}
@container(max-width:850px){
  .layout{display:block}
  nav{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr))}
  .editor{border:solid var(--line);border-width:1px 0}
}
</style>
