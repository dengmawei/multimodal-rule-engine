<script setup>
import {computed,nextTick,onBeforeUnmount,ref,shallowRef} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import {check} from '../acquisition/stream.js';
import {readFailure} from '../shared/interaction.js';
import {treeRows,verifyGraph,verifyInstance,verifyPlan,kinds,scopes} from './directory-tree.js';
import RelationForm from './RelationForm.vue';
import LoadSample from './LoadSample.vue';

const props = defineProps({data:Object,api:Object,initial:Object});
const emit = defineEmits(['busy','cancel','updated','failed']);
const {signal} = useWorkspace();
const id = ref(props.initial?.groupId ?? props.initial?.assetId ?? props.data.assets[0].assetId);
const group = ref(!!props.initial?.groupId), sample = ref(false);
const asset = computed(() => group.value ? null : props.data.assets.find(a => a.assetId === id.value));
const template = computed(() => props.data.templates.find(t => t.templateId === asset.value?.templateId));
const version = computed(() => props.data.versions.find(v => v.templateId === asset.value?.templateId &&
  v.revision === props.data.inheritedRevisions[id.value]));
const edges = shallowRef([]), projections = shallowRef([]), scope = shallowRef(null);
const rows = computed(() => treeRows(props.data.groups,props.data.assets,edges.value));
const outgoing = computed(() => edges.value.filter(e => e.parent === id.value &&
  group.value === ['TREE','GROUP_POINT'].includes(e.kind)));
const busy = ref(false), message = ref(''), error = ref('');
const additions = ref([]), values = ref({}), plan = shallowRef(null);
let live = true;
onBeforeUnmount(() => { live = false; });
const active = () => live && !signal.aborted;

async function run(task,writing=false) {
  if (busy.value) return;
  busy.value = true;
  emit('busy',true);
  message.value = error.value = '';
  try {
    await task();
  } catch (cause) {
    plan.value = null;
    if (!active()) return;
    if (cause.status === 400 && readFailure(cause) !== 'DENIED') {
      const reasons = {RELATION_CYCLE:'关系不能形成环路',MULTIPLE_PARENTS:'目标已有上级',
        INVALID_GROUP_OWNER:'组级测点须由独立实例持有',DUPLICATE_ROLE:'该角色已存在',
        DUPLICATE_POINT:'业务点 ID 已使用',INVALID_ATTRIBUTE_VALUE:'请按属性类型填写确认值'};
      error.value = reasons[cause.code] ?? '请核对输入和关系约束（'+cause.code+'）';
    } else emit('failed',cause,writing);
  } finally {
    busy.value = false;
    if (active()) emit('busy',false);
  }
}

// 整张图与目录须在同一修订。部件和组级点只投影所有者，不借父件身份修改测点。
async function readTree(data) {
  const selected = group.value ? data.groups.find(g => g.groupId === id.value) : data.groups[0];
  const graph = selected ? verifyGraph(data,selected,await props.api.graph(selected.groupId)) : null;
  const parts = group.value ? graph.groupPoints : await props.api.parts(id.value);
  for (const part of parts)
    check(data.assets.some(a => a.assetId === part.owner && a.revision === part.revision));
  if (!active()) return;
  scope.value = group.value ? graph.scope : null;
  projections.value = parts;
  edges.value = graph?.relations ?? parts.map(p => ({kind:'PART',parent:id.value,role:p.role,target:p.owner}));
}
function reset() {
  plan.value = null;
  values.value = Object.fromEntries((version.value?.attributes ?? []).map(a =>
    [a.id,props.data.attributes[id.value]?.[a.id] ?? '']));
  additions.value = template.value?.points.slice(version.value.pointCount).map(p =>
    ({templatePointId:p.templatePointId,businessPointId:id.value+'.'+p.pointCode})) ?? [];
}
function select(row) {
  void run(async () => {
    id.value = row.id;
    group.value = row.group;
    scope.value = null;
    projections.value = [];
    reset();
    await readTree(props.data);
  });
}
function preview(kind,body) {
  void run(async () => {
    const result = verifyPlan(props.data,kind,body,await props.api.preview(kind,body));
    if (active()) plan.value = {kind,body,result};
  });
}
function upgrade() {
  preview('upgrades',{id:id.value,expectedRevision:asset.value.revision,
    templateRevision:template.value.revision,points:additions.value.map(p => ({...p}))});
}
function save() {
  const {kind,body} = plan.value ?? {kind:'attributes',body:{id:id.value,
    expectedRevision:asset.value.revision,attributes:{...values.value}}};
  void run(async () => {
    const receipt = kind === 'attributes' ? await props.api.change({kind,id:id.value,
      expectedRevision:body.expectedRevision,body:{attributes:body.attributes}}) :
      verifyPlan(props.data,kind,body,await props.api.preview(kind,body,true));
    if (!active()) return;
    const fresh = await props.api.read();
    if (!active()) return;
    await readTree(fresh);
    if (!active()) return;
    if (kind === 'relations') {
      check(fresh.directoryRevision === receipt.directoryRevision && edges.value.some(edge =>
        ['kind','parent','role','target'].every(k => body[k] === edge[k])) === body.active);
    } else verifyInstance(props.data,fresh,body,receipt);

    emit('updated',fresh);
    await nextTick();
    reset();
    message.value = kind === 'relations' ? '关系已回读确认' : id.value+' 已回读确认 · 实例 R'+receipt.revision;
  },true);
}
select({id:id.value,group:group.value});
</script>

<template>
  <div class="section-heading">
    <h2>资产树 <small>目录 R{{data.directoryRevision}}</small></h2>
    <div class="actions">
      <button :disabled="busy" @click="sample=!sample">{{sample ? '返回当前目录' : 'U01 统计样例'}}</button>
      <button :disabled="busy" @click="emit('cancel')">关闭</button>
    </div>
  </div>
  <LoadSample v-if="sample"/>
  <div v-else class="layout" :inert="busy">
    <nav aria-label="机组与实例">
      <button v-for="(row,i) in rows" :key="i" :style="{'--depth':Math.min(6,row.depth)}"
        :aria-pressed="row.id===id && group===row.group" @click="select(row)">
        <small>{{row.group ? '机组' : '实例'}}</small>{{row.id}}
      </button>
    </nav>
    <section>
      <p v-if="message" class="notice" role="status">{{message}}</p>
      <p v-if="error" class="error" role="alert">{{error}}</p>
      <p v-if="!data.writable" class="muted">当前授权仅可查看。</p>
      <template v-if="group && scope">
        <h3>{{id}} · 成员范围</h3>
        <dl class="scope">
          <div v-for="(label,key) in scopes" :key="key">
            <dt>{{label}}</dt><dd>{{scope[key].length}} 台</dd>{{scope[key].join('、')}}
          </div>
        </dl>
        <p class="muted">按实例去重。仅直属成员用于冻结，关系编辑不会改写成员或历史快照。</p>
      </template>
      <template v-if="asset">
        <h3>{{asset.name}} · {{id}} <small>实例 R{{asset.revision}}</small></h3>
        <p>{{template.name}} / {{template.templateId}} R{{version.revision}}　{{version.allowExtensions ? '允许扩展' : '禁止扩展'}}</p>
        <div class="point" v-for="p in asset.points" :key="p.businessPointId">
          <span>{{p.name}} · {{p.unit}}<small>{{p.businessPointId}}</small></span>
          <span v-if="p.binding">{{p.binding.acquisitionPointId}} <small>{{p.binding.deviceId}} · 绑定 R{{p.binding.bindingRevision}}</small></span>
          <span v-else class="danger">未绑定</span>
        </div>
        <form v-if="version.attributes.length && !plan" @submit.prevent="save">
          <h4>静态属性</h4>
          <label v-for="attr in version.attributes" :key="attr.id">
            {{attr.id}} · {{attr.type}} {{attr.unit}}
            <input v-model="values[attr.id]" :aria-label="attr.id" :readonly="!data.writable" placeholder="待确认" required>
          </label>
          <button v-if="data.writable" class="primary">确认全部属性</button>
        </form>
        <form v-if="version.revision!==template.revision && !plan" @submit.prevent="upgrade">
          <h4>升级至模板 R{{template.revision}}</h4>
          <label v-for="item in additions" :key="item.templatePointId">
            {{item.templatePointId}} · 新业务点 ID
            <input v-model.trim="item.businessPointId" required maxlength="128">
          </label>
          <button>预检升级</button>
        </form>
      </template>
      <p v-for="p in projections" :key="p.role">{{group ? '组级测点' : '直接部件'}} · {{p.role}}
        <button class="text-button" @click="select({id:p.owner,group:false})">{{p.owner}} R{{p.revision}}</button>
        {{p.points.map(point => point.businessPointId).join('、')}}
      </p>
      <div v-if="plan" class="plan">
        <template v-if="plan.kind==='upgrades'">
          <h4>升级差异 · R{{plan.result.fromTemplate}} → R{{plan.result.toTemplate}}</h4>
          <p>新增未绑定点　{{plan.result.added.join('、') || '无'}}</p>
          <p>保留绑定　{{plan.result.retainedBindings.join('、') || '无'}}</p>
          <p>待确认属性　{{plan.result.pendingAttributes.join('、') || '无'}}</p>
          <p>受影响机组　{{plan.result.affectedGroups.join('、') || '无'}}</p>
        </template>
        <template v-else>
          <h4>{{plan.body.active ? '添加' : '移除'}}{{kinds[plan.body.kind]}} · {{plan.body.role}} → {{plan.body.target}}</h4>
          <p v-if="!plan.result.impacts.length">无机组范围变化</p>
          <div v-for="g in plan.result.impacts" :key="g.groupId">
            <strong>{{g.groupId}} · 保留 {{g.snapshots.length}} 份快照</strong>
            <div v-for="(label,key) in scopes" :key="key">{{label}}　{{g.before[key].join('、') || '空'}} → {{g.after[key].join('、') || '空'}}</div>
          </div>
        </template>
        <div class="actions">
          <button @click="plan=null">返回编辑</button>
          <button v-if="data.writable" class="primary" @click="save">{{plan.kind==='upgrades' ? '确认升级' : '确认关系'}}</button>
        </div>
      </div>
      <RelationForm v-else :key="group+':'+id+':'+data.directoryRevision" :data="data" :id="id"
        :group="group" :edges="outgoing" @preview="preview('relations',$event)"/>
    </section>
  </div>
</template>

<style scoped>
.layout{display:grid;grid-template-columns:22% minmax(0,1fr);gap:20px}
nav{background:var(--raised);padding:8px;border-radius:8px;max-height:60dvh;overflow:auto}
nav button{border:0;background:none;justify-content:start;gap:8px;width:100%;padding-left:calc(8px + var(--depth)*14px)}
nav [aria-pressed=true]{color:var(--cyan);background:var(--tint);font-weight:bold}
h3,h4{margin:0 0 10px}
h2 small,h3 small{font-weight:400}
.point,label{display:grid;grid-template-columns:1fr 1fr;align-items:center;gap:10px;padding:9px 0;border-top:1px solid var(--line)}
input{min-width:0}
.point small{display:block}
form,.plan{padding:14px;margin-top:12px;background:var(--raised);border-radius:7px}
.plan,.scope div:first-child{background:var(--tint)}
.scope{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;font-size:13px}
.scope div{background:var(--raised);padding:12px;border-radius:6px}
dd{margin:4px 0;font-size:21px;font-weight:bold;color:var(--cyan)}
@media(max-width:700px){
  .layout,.scope{grid-template-columns:minmax(0,1fr);gap:8px}
  nav{max-height:18dvh}
  .scope div{padding:8px}
  dt{display:inline-block;min-width:55%}
  dd{display:inline;font-size:16px;margin-right:10px}
  label{grid-template-columns:1fr}
}
</style>
