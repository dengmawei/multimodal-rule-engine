<script setup>
import {computed,ref,shallowRef,watch,onBeforeUnmount} from 'vue';
import RevisionDiff from '../shared/RevisionDiff.vue';
import {sameStream} from '../acquisition/stream.js';

const props = defineProps({api:Object,group:Object,data:Object,context:Object,busy:Boolean});
const emit = defineEmits(['edit','bind','denied','checked','freeze']);
const freezeDialog = ref(null), revision = ref('');
function freeze() {
  if (missing.value.length || !pointId.value || props.busy) return;
  freezeDialog.value.close();
  emit('freeze',{kind:'snapshots',id:props.group.groupId,expectedRevision:props.group.revision,
    body:{templatePointId:pointId.value,revision:revision.value}});
}
const version = ref(''), diff = shallowRef(null), error = ref(''), reading = ref(false);
const assets = computed(() => new Map(props.data.assets.map(a => [a.assetId,a])));
const points = computed(() => {
  const found = new Map();
  for (const id of props.group.members) {
    for (const p of assets.value.get(id).points) if (p.templatePointId) found.set(p.templatePointId,p.name);
  }
  return [...found].map(([id,name]) => ({id,name}));
});
const pointId = ref(props.context?.templatePointId ?? points.value[0]?.id);
const members = computed(() => props.group.members.map(id => {
  const asset = assets.value.get(id);
  const point = asset.points.find(p => p.templatePointId && p.templatePointId === pointId.value);
  return {asset,point,id};
}));
const missing = computed(() => members.value.filter(m => !m.point?.binding));
const changes = computed(() => {
  if (!diff.value) return [];
  const {before,added,removed} = diff.value;
  const rows = [
    ...added.map(id => ({label:'新增 ' + id,before:'未加入',after:missing.value.some(m => m.id === id) ? '缺绑' : '已绑定'})),
    ...removed.map(id => ({label:'移除 ' + id,before:'成员',after:'已移除'}))
  ];
  for (const {id,point} of members.value) {
    if (!diff.value.bindingChanges.includes(id)) continue;
    const old = before.bindings[id];
    if (!old) continue;
    const b = point?.binding;
    rows.push({label:id + ' 绑定',before:old.acquisitionPointId + ' · ' + old.bindingRevision,
        after:b ? b.acquisitionPointId + ' · ' + b.bindingRevision : '缺绑'});
  }
  return rows;
});
let read = 0;
async function compare() {
  const ticket = ++read;
  diff.value = null;
  error.value = '';
  reading.value = false;
  emit('checked',null);
  if (!version.value) return;
  const ref = props.group.snapshots.find(s => s.revision === version.value);
  if (!ref || (props.context && ref.contentDigest !== props.context.snapshot.contentDigest)) {
    error.value = '无法核对原快照，请检查修订、摘要和权限。';
    return;
  }
  reading.value = true;
  try {
    const result = await props.api.compare(props.group,ref);
    if (read !== ticket) return;
    const key = result.before.template.templatePointId;
    if (props.context && (key !== props.context.templatePointId ||
        !sameStream(result.before.stream.ref,props.context.source))) throw new Error();
    pointId.value = key;
    if (result.missing.length !== missing.value.length || missing.value.some(m => !result.missing.includes(m.id)))
      throw new Error();
    diff.value = result;
    emit('checked',result);
  } catch (cause) {
    if (read !== ticket) return;
    if ([401,403].includes(cause.status)) emit('denied',cause);
    else error.value = '修订或成员清单无法核对，请刷新目录后重试。';
  } finally {
    if (read === ticket) reading.value = false;
  }
}
watch(() => props.group, () => {
  if (props.context) version.value = props.context.snapshot.revision;
  else if (!version.value && !points.value.some(p => p.id===pointId.value)) pointId.value=points.value[0]?.id;
  void compare();
},{immediate:true});
onBeforeUnmount(() => read++);
</script>

<template>
  <div class="section-heading">
    <h2>{{group.groupId}} · {{members.length}} 个成员</h2>
    <div v-if="data.writable && !context" class="actions">
      <button @click="emit('edit')">编辑成员</button>
      <button :disabled="!!missing.length || !pointId || busy || reading" @click="revision='';freezeDialog.showModal()">冻结新快照</button>
    </div>
  </div>
  <div class="criteria">
    <label>模板测点<select v-model="pointId" :disabled="!!version || !!context">
      <option v-for="p in points" :key="p.id" :value="p.id">{{p.name}} · {{p.id}}</option>
    </select></label>
    <label>对比历史快照<select v-model="version" :disabled="!!context" @change="compare">
      <option value="">仅看候选</option>
      <option v-for="s in group.snapshots" :key="s.revision" :value="s.revision">R{{s.revision}}</option>
    </select></label>
  </div>
  <p v-if="error" class="error" role="alert">{{error}}</p>
  <p v-if="reading" role="status">正在核对原快照…</p>
  <p v-if="missing.length" class="warning">缺绑 {{missing.length}} 项，完整机组暂不可用。</p>
  <div v-for="{id,asset,point} in members" :key="id" class="asset-line">
    <span><strong>{{id}}</strong>　{{asset.name}}<small>{{point?.businessPointId ?? '无此模板点'}}</small></span>
    <span v-if="point?.binding">{{point.binding.deviceId}} / {{point.binding.fieldPath}}<small>{{point.binding.acquisitionPointId}} · 绑定修订 {{point.binding.bindingRevision}}</small></span>
    <span v-else class="danger">缺绑</span>
    <button v-if="point && data.writable && (!context || (diff && !point.binding))"
      :aria-label="(point.binding ? '换绑 ' : '补绑 ')+id" @click="emit('bind',asset,point)">{{point.binding ? '换绑' : '补绑'}}</button>
  </div>
  <section v-if="diff" class="history">
    <h3>R{{version}} · 只读快照</h3>
    <p>{{diff.before.members.join('、')}}（{{diff.before.members.length}} 个成员）</p>
    <details>
      <summary>查看原绑定与摘要</summary>
      <p v-for="id in diff.before.members" :key="id">{{id}} · {{diff.before.bindings[id].businessPointId}} ←
        {{diff.before.bindings[id].deviceId}} / {{diff.before.bindings[id].fieldPath}} · {{diff.before.bindings[id].acquisitionPointId}}</p>
      <code>{{diff.before.ref.contentDigest}}</code>
    </details>
    <RevisionDiff v-if="changes.length" :before="'R'+version" :after="group.revision" :changes="changes"/>
    <p v-else>成员与绑定无变化。</p>
  </section>
  <dialog ref="freezeDialog">
    <form @submit.prevent="freeze">
      <h2>冻结新快照</h2>
      <p>{{group.groupId}} · {{pointId}} · {{group.members.join('、')}}</p>
      <p>新修订不可覆盖。冻结不会切换正在运行的规则。</p>
      <label>快照修订<input v-model="revision" required inputmode="numeric" pattern="0|[1-9][0-9]*" maxlength="128"></label>
      <div class="actions">
        <button type="button" @click="freezeDialog.close()">取消</button>
        <button class="primary" :disabled="group.snapshots.some(s=>s.revision===revision)">确认冻结</button>
      </div>
    </form>
  </dialog>
</template>

<style scoped>
.criteria{display:flex;flex-wrap:wrap;gap:12px;margin-bottom:16px}
.criteria label{display:grid;gap:5px;color:var(--muted);min-width:0;font-size:13px}
.criteria select{color:var(--ink);min-width:0;width:100%;font-size:14px}
.warning{color:var(--amber);background:var(--warning);padding:9px 12px}
.history{margin-top:20px;padding-left:16px;border-left:3px solid var(--control)}
.history h3{margin-bottom:4px}
</style>
