<script setup>
import {computed, reactive, ref, shallowRef} from 'vue';
import {types} from './model.js';
import {scopeCounts, upgrade} from './tree.js';
import LoadSample from './LoadSample.vue';

const props = defineProps({data:Object,initial:String});
defineEmits(['cancel']);
const draft = props.data;
const showSample = ref(false);
const assets = new Map(draft.assets.map(a => [a.assetId,a]));
const id = ref(assets.has(props.initial) ? props.initial : draft.assets[0].assetId);
const preview = shallowRef(null);
const upgraded = computed(() => preview.value?.assets.find(a => a.assetId === id.value));
const current = computed(() => upgraded.value ?? assets.get(id.value));
const template = computed(() => draft.templates.find(t => t.templateId === current.value.templateId));
const direct = ref([id.value]);
const groups = ref(props.data.groups.filter(g => g.members.includes(id.value)).map(g => g.groupId));
const children = computed(() => draft.groups.filter(g => groups.value.includes(g.groupId)));
const links = reactive(new Map());
const attributes = reactive(new Map());
const parts = reactive(new Map());
const members = computed(() => [...new Set([...direct.value,...children.value.flatMap(g => g.members)])]);
const counts = computed(() => scopeCounts(direct.value,children.value,links));
const query = ref(''), related = ref('');
const error = ref(''), applied = ref('');
const instanceList = computed(() => draft.assets.filter(a =>
  [a.assetId,a.name,...a.points.map(p => p.binding?.deviceId)].join(' ').toLowerCase().includes(query.value.toLowerCase())));
const pointKey = point => JSON.stringify([id.value,point.businessPointId]);
function updateValue(values,key,event) {
  const input = event.target;
  if (input.type === 'number' && input.value && !(input.valueAsNumber > 0)) {
    input.value = '';
  }
  values.set(key,input.value);
}
const spec = ref(blankSpec());
const selected = ref([id.value]);
const candidates = computed(() => draft.assets.filter(a => a.templateId === template.value.templateId));
const affected = computed(() => selected.value.map(key => assets.get(key)));
const retained = computed(() => affected.value.reduce((n,a) => n+a.points.filter(p => p.binding).length,0));

function blankSpec() {
  return {templatePointId:'',name:'',pointCode:'',type:'FLOAT64',unit:''};
}
function choose(next) {
  id.value = next;
  related.value = error.value = '';
  selected.value = [next];
  spec.value = blankSpec();
}
function link(target,add) {
  const ids = new Set(links.get(id.value));
  if (add) ids.add(target);
  else ids.delete(target);
  links.set(id.value,[...ids]);
  related.value = '';
}
function apply() {
  error.value = applied.value = '';
  try {
    preview.value = upgrade(draft,template.value.templateId,{...spec.value},selected.value);
    applied.value = '已预演升级至 R'+preview.value.template.revision+'，保留 '+retained.value+' 项绑定。';
    choose(selected.value[0]);
  } catch (cause) {
    error.value = cause.message;
  }
}
</script>

<template>
  <div class="section-heading">
    <h2>资产树预演</h2>
    <button @click="showSample=!showSample">{{showSample ? '返回资产树' : 'U01 统计样例'}}</button>
    <button @click="$emit('cancel')">关闭预演</button>
  </div>
  <LoadSample v-if="showSample"/>
  <div v-show="!showSample">
  <p class="notice">仅在当前窗口模拟组织范围、属性和模板变更，关闭即丢弃。不会写入资产库或更新运行快照。</p>
  <div class="tree-grid">
    <aside>
      <h3>业务单元 · 目录预演</h3>
      <div class="branches">
        <details open>
          <summary>直属实例（{{direct.length}}）</summary>
          <button v-for="key in direct" :key="key" class="text-button" :aria-pressed="id===key" @click="choose(key)">{{key}}　{{assets.get(key).name}}</button>
        </details>
        <details v-for="g in children" :key="g.groupId">
          <summary>{{g.groupId}} · {{g.members.length}} 个成员</summary>
          <button v-for="key in g.members" :key="key" class="text-button" :aria-pressed="id===key" @click="choose(key)">{{key}}　{{assets.get(key).name}}</button>
        </details>
      </div>
      <details>
        <summary>调整直属实例与下级机组</summary>
        <label v-for="g in draft.groups" :key="g.groupId"><input type="checkbox" v-model="groups" :value="g.groupId">下级 {{g.groupId}}</label>
        <input type="search" v-model.trim="query" aria-label="查找直属实例" placeholder="按实例或设备查找">
        <div class="branches">
          <label v-for="a in instanceList" :key="a.assetId"><input type="checkbox" v-model="direct" :value="a.assetId">直属 {{a.assetId}} · {{a.name}}</label>
        </div>
      </details>
    </aside>
    <section>
      <dl>
        <div v-for="(label,i) in ['直属成员','含下级成员','含关联资产去重']" :key="label">
          <dt>{{label}}</dt><dd>{{counts[i]}}</dd>
        </div>
      </dl>
      <h3>{{id}} · {{current.name}}　<small>{{template.name}} R{{upgraded ? preview.template.revision : (draft.inheritedRevisions?.[id] ?? template.revision)}} · 实例 R{{current.revision}}</small></h3>
      <p v-if="!members.includes(id)" class="danger">当前实例已在统计树外，请重新选择树内成员。</p>
      <div class="actions">
        <label>额定功率（kW）
          <input type="number" min="0" step="any" placeholder="未设置" :value="attributes.get(id)"
            @change="updateValue(attributes,id,$event)">
        </label>
        <label>关联实例
          <select v-model="related">
            <option value="">选择目标</option>
            <option v-for="a in draft.assets" :key="a.assetId" :value="a.assetId"
              :disabled="a.assetId===id || links.get(id)?.includes(a.assetId)">{{a.assetId}} · {{a.name}}</option>
          </select>
        </label>
        <button :disabled="!related" @click="link(related,true)">添加关系</button>
      </div>
      <div class="actions">
        <button v-for="key in links.get(id)" :key="key" class="text-button" @click="link(key,false)">移除关联 {{key}}</button>
      </div>
      <h3>部件与测点</h3>
      <div class="path" v-for="p in current.points" :key="p.businessPointId">
        <label>部件角色
          <input :aria-label="p.name+'部件角色'" :value="parts.get(pointKey(p))" maxlength="64" placeholder="未分配"
            @input="updateValue(parts,pointKey(p),$event)">
        </label>
        <span>{{p.name}} · {{p.unit}}<small>{{p.businessPointId}}</small></span>
        <span v-if="p.binding"><strong>{{p.binding.acquisitionPointId}}</strong>
          <small>{{p.binding.deviceId}} · 绑定 R{{p.binding.bindingRevision}}</small>
        </span>
        <span v-else class="danger">未绑定</span>
      </div>
      <div v-if="preview" class="notice" role="status">
        {{applied}} 新增未绑定点「{{preview.template.points.at(-1).name}}」。未选实例保留原版。
        <div class="branches">
          <button v-for="a in preview.assets" :key="a.assetId" class="text-button" @click="choose(a.assetId)">
            {{a.assetId}} · 实例 R{{assets.get(a.assetId).revision}} → R{{a.revision}}
          </button>
        </div>
        <button @click="preview=null">撤销升级预演</button>
      </div>
      <details v-else>
        <summary>升级模板 · 新增继承点</summary>
        <form @submit.prevent="apply">
          <div class="branches targets">
            <label v-for="a in candidates" :key="a.assetId">
              <input type="checkbox" v-model="selected" :value="a.assetId">
              升级 {{a.assetId}} · 实例 R{{a.revision}} · 已绑 {{a.points.filter(p=>p.binding).length}} 项
            </label>
          </div>
          <p>R{{template.revision}} → R{{String(BigInt(template.revision)+1n)}} · {{affected.length}} 个实例各新增 1 个未绑定点，保留 {{retained}} 项绑定。</p>
          <div class="fields">
            <label>模板点 ID<input required v-model.trim="spec.templatePointId"></label>
            <label>点码<input required v-model.trim="spec.pointCode"></label>
            <label>测点名称<input required v-model.trim="spec.name"></label>
            <label>类型<select v-model="spec.type"><option v-for="type in types" :key="type">{{type}}</option></select></label>
            <label>单位<input required v-model.trim="spec.unit"></label>
            <button class="primary" :disabled="!selected.length">预演升级</button>
          </div>
          <p v-if="error" role="alert" class="error">{{error}}</p>
        </form>
      </details>
    </section>
  </div>
  </div>
</template>

<style scoped>
.tree-grid{display:grid;grid-template-columns:minmax(200px,28%) minmax(0,1fr);gap:var(--gap)}
aside{border-right:1px solid var(--line);padding-right:14px;min-width:0}
.branches{max-height:38dvh;overflow:auto;border-left:1px solid var(--control);padding-left:12px}
.branches button{width:100%;justify-content:start;text-align:left}
[aria-pressed=true]{background:var(--tint);font-weight:700}
dl,.fields,.path{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:10px;align-items:center}
dl{background:var(--raised);padding:12px 16px;margin:0 0 16px}
dt, label{font-size:13px;color:var(--muted)}
dd{font-size:22px;color:var(--ink);font-weight:bold;margin:0}
.tree-grid .actions,.fields{align-items:end;margin:0 0 10px;justify-content:start}
.tree-grid .actions:empty{display:none}
label,.path small{display:block}
.targets{max-height:18dvh}
aside label,.targets label{display:flex;align-items:center;gap:6px;padding:5px 0}
input,select{display:block;color:var(--ink);max-width:100%}
.actions input,.actions select{width:160px}
.path{padding:10px 0;border-block-start:1px solid var(--line)}
.path strong{color:var(--good)}
@media(max-width:740px){
  .tree-grid{grid-template-columns:minmax(0,1fr)}
  aside{border:0;padding:0}
  .branches{max-height:20dvh}
  .fields,.path{grid-template-columns:repeat(2,minmax(0,1fr))}
  .path label{grid-column:1/-1}
  dl{align-items:end;padding:10px}
}
</style>
