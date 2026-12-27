<script setup>
import {computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import {AssetApi} from '../api/asset-api.js';
import {readFailure} from '../shared/interaction.js';
import ObjectList from '../shared/ObjectList.vue';
import AssetEditor from './AssetEditor.vue';
import BindingForm from './BindingForm.vue';
import GroupDetail from './GroupDetail.vue';
import PointPicker from '../graph/PointPicker.vue';
import {commitBindings} from './binding-list.js';
import {bindingConfirmed, mismatch} from './model.js';
import {revision} from '../preview/wire-values.js';

const props = defineProps({preset:Object, source:Object, context:Object});
const DirectoryTree = defineAsyncComponent(() => import('./DirectoryTree.vue'));
const AssetTree = defineAsyncComponent(() => import('./AssetTree.vue'));
const PointActivity = defineAsyncComponent(() => import('./PointActivity.vue'));
const MeteringEditor = defineAsyncComponent(() => import('./MeteringEditor.vue'));
const BindingList = defineAsyncComponent(() => import('./BindingList.vue'));
const emit = defineEmits(['return','locate','binding-changed']);
const {space,client,route,signal} = useWorkspace();
const api = new AssetApi(client,space);
const tabs = {templates:'模板',assets:'实例',groups:'机组'};
const tab = ref('assets'), id = ref('');
watch(route,target => {
  if (target.view!=='assets' || props.preset) return;
  tab.value = target.category ?? (target.group ? 'groups' : target.template ? 'templates' : 'assets');
  id.value = target.group ?? target.template ?? target.asset ?? target.member ?? '';
},{immediate:true});
const data = shallowRef(null), error = ref(''), notice = ref(''), busy = ref(false);
const dialog = ref(null), form = shallowRef(null), detail = ref(null);
const refreshAfterEdit = ref(false);
// 历史导航可能复用资产面板。离开原对象即卸载资源读序，旧位置的回执不能更新新位置。
watch([tab,id],()=>{
  if (form.value?.kind !== 'metering') return;
  busy.value = false;
  close();
});
const checked = shallowRef(null), changed = shallowRef(null);
const progress = ref('');
const choices = computed(() => (data.value?.[tab.value] ?? []).map(row => ({
  id:row.assetId ?? row.templateId ?? row.groupId,revision:row.revision,
  label:row.name ?? row.groupId, detail:row.members?.join('、') ??
    [row.templateId,...row.points.flatMap(p => [p.name,p.businessPointId ?? p.templatePointId,
      p.binding?.deviceId,p.binding?.acquisitionPointId,p.binding?.stream.sourceInstanceId])].join(' '),
  data:row
})));
const current = computed(() => choices.value.find(row => row.id === id.value)?.data);
const version = computed(() => data.value?.versions?.find(v => v.templateId === current.value?.templateId &&
  v.revision === (tab.value === 'assets' ? data.value.inheritedRevisions[id.value] : current.value?.revision)));
const canReturn = computed(() => {
  const update = changed.value;
  const selection = checked.value;
  if (!update || !selection || selection.missing.length || selection.groupRevision !== current.value?.revision ||
      !selection.members.includes(update.assetId)) return false;
  const asset = data.value.assets.find(a => a.assetId === update.assetId);
  return asset?.revision === update.revision &&
    asset.points.some(p => p.businessPointId === update.businessPointId &&
      p.binding?.bindingRevision === update.bindingRevision);
});
let live = true;
onBeforeUnmount(() => { live = false; });

function select(next, key = '') {
  tab.value = next;
  id.value = key;
  notice.value = '';
  checked.value = null;
  if (!props.preset && !props.context) {
    const field = {groups:'group',templates:'template',assets:'asset'}[next];
    emit('locate',key ? {[field]:key} : {category:next});
  }
  if (key) void nextTick(() => {
    detail.value?.focus({preventScroll:true});
    if (matchMedia('(max-width:850px)').matches) detail.value?.scrollIntoView({block:'start'});
  });
}
async function open(kind, item = null, point = null) {
  form.value = {kind,item,point};
  await nextTick();
  dialog.value?.showModal();
}
function close() {
  if (busy.value) return;
  dialog.value?.close();
  form.value = null;
  if (refreshAfterEdit.value) {
    refreshAfterEdit.value = false;
    void load();
  }
}
function locateBinding({asset,point}) {
  close();
  select('assets',asset.assetId);
  notice.value = point.businessPointId+' 未绑定，请核对采集点。';
  if (data.value.writable && !busy.value) bind(asset,point);
}
function denyResource(cause) {
  busy.value = refreshAfterEdit.value = false;
  fail(cause);
}
function bind(asset, point) {
  void open('bindings',asset,point);
}
function locatePoint(point) {
  close();
  select('assets',point.assetId);
  notice.value = point.binding.acquisitionPointId+' → '+point.businessPointId+' · 绑定修订 '+point.binding.bindingRevision;
}

async function applyList(selected) {
  if (busy.value || !data.value?.writable || !selected.length) return;
  busy.value = true;
  checked.value = changed.value = null;
  notice.value = error.value = '';
  const active = () => live && !signal.aborted;
  let count = 0;
  try {
    const fresh = await commitBindings(api, selected, active, line => {
      progress.value = line ? '正在提交第 '+line+' 行' : '正在复核全部已选绑定';
      if (line) count++;
    });
    if (!active()) return;
    data.value = fresh;
    select('assets',selected[0].row.assetId);
    notice.value = '已回读确认 '+selected.length+' 项绑定。';
  } catch (cause) {
    if (!active()) return;
    fail(cause,true);
    if (readFailure(cause) !== 'DENIED') {
      error.value = progress.value+'时中止。'+error.value+' 尚有 '+(selected.length-count)+
        ' 项未提交。请刷新并重新预检，核对已提交行。';
    }
  } finally {
    busy.value = false;
    close();
  }
}
function fail(cause, writing = false, receipt = null) {
  form.value = null;
  dialog.value?.close();
  data.value = checked.value = changed.value = null;
  notice.value = '';
  // 清除工作台标题和当前地址里的旧定位，避免拒绝后仍展示实例标识。
  if (readFailure(cause) === 'DENIED' && !props.preset && !props.context) emit('locate',{});
  const reasons = {
    ASSET_REVISION_CONFLICT:'修订已过时，请刷新并重新核对。',
    BINDING_READBACK_MISMATCH:'绑定回读与本次变更不符，请刷新核对来源和修订，勿重复提交。',
    SNAPSHOT_REVISION_CONFLICT:'此快照修订已存在，请刷新目录。',
    STREAM_REVISION_CONFLICT:'来源修订已变更，请重新查询采集点。',
    UNREGISTERED_BINDING:'设备与采集点不匹配，请重新查询采集目录。',
    DUPLICATE_POINT:'业务点或点码已使用，请刷新并核对。',
    DUPLICATE_BINDING:'机组内设备重复，请核对绑定。',
    POINT_PRODUCER_CONFLICT:'该测点已有规则来源或预留，请先核对影响路径。',
    FIELD_MISMATCH:'采集点用途不符。',TYPE_MISMATCH:'类型不兼容。',UNIT_MISMATCH:'单位不兼容。',
    STREAM_MISMATCH:'来源或流修订不一致。',BINDING_MISSING:'成员缺绑，请先补齐。'
  };
  error.value = readFailure(cause) === 'DENIED' ? '无权操作业务资产，请核对空间和授权。' :
    reasons[cause.code] ?? (receipt ? '变更已提交，暂时无法回读目录。请刷新查证。' :
      writing && (!cause.status || cause.status >= 500)
      ? '写入结果待核实，请刷新目录查证，勿重复提交。' :
      writing ? '资产变更被拒绝，请刷新后核对对象和修订。' : '无法读取业务资产，当前状态未知。请检查服务与空间权限。');
}

// 变更回执不能替代目录。重读同一对象、修订和绑定后，才允许携带结果返回输入节点。
async function load(command = null) {
  if (busy.value) return;
  busy.value = true;
  error.value = notice.value = '';
  checked.value = null;
  let receipt;
  try {
    if (command) receipt = await api.change(command);
    if (!live || signal.aborted) return;
    if (props.context && receipt) emit('binding-changed',props.context);
    const fresh = await api.read();
    if (!live || signal.aborted) return;
    if (!command) {
      data.value = fresh;
      return;
    }
    const {kind,id:key,body} = command;
    const target = ['bindings','extensions'].includes(kind) ? 'assets' : kind==='snapshots' ? 'groups' : kind==='releases' ? 'templates' : kind;
    const object = fresh[target].find(row => (row.assetId ?? row.templateId ?? row.groupId) === key);
    if (!object || object.revision !== receipt.revision)
      throw {code:'ASSET_REVISION_CONFLICT'};
    if (kind === 'releases') {
      const next = fresh.versions.find(v => v.templateId === key && v.revision === receipt.revision);
      if (!next || next.allowExtensions !== body.allowExtensions ||
          revision(receipt.revision) !== revision(command.expectedRevision)+1n ||
          !body.points.every(p => object.points.some(q => q.templatePointId === p.templatePointId)) ||
          !body.attributes.every(a => next.attributes.some(b => b.id === a.id && b.unit === a.unit && b.type === a.type)))
        throw {code:'ASSET_REVISION_CONFLICT'};
    }
    if (kind === 'bindings') {
      const point = object.points.find(p => p.businessPointId === body.businessPointId);
      const previous = data.value.assets.find(a => a.assetId === key)
        ?.points.find(p => p.businessPointId === body.businessPointId);
      if (!previous || revision(receipt.revision) !== revision(command.expectedRevision)+1n ||
          !bindingConfirmed(previous.binding,point?.binding,body))
        throw {code:'BINDING_READBACK_MISMATCH'};
      changed.value = {assetId:key,revision:object.revision,businessPointId:point.businessPointId,
        bindingRevision:point.binding.bindingRevision};
    }
    data.value = fresh;
    if (kind !== 'bindings' || tab.value !== 'groups') select(target,key);
    notice.value = key + ' 已保存，修订 ' + receipt.revision + '。';
  } catch (cause) {
    if (live) fail(cause,!!command,receipt);
  } finally {
    busy.value = false;
    close();
  }
}
void load();
</script>

<template>
  <section class="asset-panel" aria-label="资产维护">
    <div class="section-heading">
      <h2 v-if="preset">选择业务点</h2>
      <h1 v-else>业务资产</h1>
      <div class="actions">
        <template v-if="data && !preset && !context">
          <button :disabled="busy || !data.assets.length" @click="open(data.versions ? 'directory' : 'tree')">{{data.versions ? '资产树' : '资产树预演'}}</button>
          <button :disabled="busy" @click="open('picker')">定位业务点</button>
          <button v-if="data.writable" :disabled="busy" @click="open('list')">业务绑定 Excel</button>
        </template>
        <button :disabled="busy" @click="load()">刷新资产</button>
        <button v-if="context && !canReturn" :disabled="busy" @click="emit('return',null)">{{changed ? '返回输入节点' : '取消并返回输入节点'}}</button>
        <button v-if="context && canReturn" class="primary" :disabled="busy"
          @click="emit('return',{...changed,groupId:id,groupRevision:current.revision,members:checked.members})">返回并重查计划</button>
      </div>
    </div>
    <p v-if="busy" role="status">正在核对资产目录…</p>
    <p v-if="error" role="alert" class="error">{{error}}</p>
    <p v-if="notice" role="status" class="notice">{{notice}}</p>
    <div v-if="data" class="asset-grid" :class="{single:context}" :inert="busy">
      <aside v-if="!context">
        <div v-if="!preset" class="switch">
          <button v-for="(label,key) in tabs" :key="key" :aria-pressed="tab===key" @click="select(key)">{{label}}</button>
        </div>
        <ObjectList :label="'筛选'+tabs[tab]" :scope="space+'/'+tab" :items="choices" :remember="preset ? undefined : 'assets'"
          :placeholder="tab==='assets' ? '按实例、设备或采集点查找' : undefined"
          :empty="'暂无'+tabs[tab]" :selected="current ? {id,revision:current.revision} : null"
          @select="select(tab,$event.id)">
          <template #default="{item}">
            <span><strong>{{item.label}}</strong><small>{{item.data.members ? item.data.members.length+' 个成员' : item.data.points.length+' 个测点'}}</small></span>
            <code v-if="item.label!==item.id">{{item.id}}</code>
          </template>
        </ObjectList>
        <button v-if="data.writable && !preset" class="primary create" :disabled="tab==='assets' && !data.templates.length"
          @click="open(tab)">新建{{tabs[tab]}}</button>
      </aside>
      <section ref="detail" class="detail" tabindex="-1">
        <p v-if="!data.writable" class="notice">当前授权仅可查看。</p>
        <p v-if="!current" class="muted">{{id ? '原对象不可用，请核对定位信息。' :
          !data.templates.length ? '从模板开始，定义实例继承的业务点。' : '请选择'+tabs[tab]+'查看明细。'}}</p>
        <template v-else>
          <div class="section-heading">
            <p class="muted">{{tabs[tab]}} {{id}}　修订 {{current.revision}}</p>
            <button v-if="!preset&&!context&&tab!=='templates'" :disabled="busy"
              @click="open('metering',{kind:tab==='groups'?'GROUP':'ASSET',id})">日历与计量关系</button>
          </div>
          <GroupDetail v-if="tab==='groups'" :key="id" :api="api" :group="current" :data="data" :context="context" :busy="busy" @freeze="load"
            @edit="open('groups',current)" @bind="bind" @denied="fail" @checked="checked=$event"/>
          <template v-else>
            <div class="section-heading">
              <h2>{{current.name}}</h2>
              <button v-if="data.writable && tab==='templates' && version && !preset" @click="open('releases',current)">发布模板新版</button>
              <button v-if="data.writable && tab==='assets' && !preset && version?.allowExtensions!==false" @click="open('extensions',current)">扩展业务点</button>
            </div>
            <p v-if="tab==='assets'">继承模板 {{current.templateId}} <span v-if="version">R{{version.revision}} · {{version.allowExtensions ? '允许扩展' : '禁止扩展'}}</span></p>
            <p v-for="attr in version?.attributes" :key="attr.id">{{attr.id}} · {{attr.type}} {{attr.unit}}
              <strong v-if="tab==='assets'">{{data.attributes[id]?.[attr.id] ?? '待确认'}}</strong>
            </p>
            <div v-for="p in current.points" :key="p.businessPointId ?? p.templatePointId" class="asset-line">
              <span><strong>{{p.name}}</strong>　{{p.pointCode}} · {{p.type}} {{p.unit}}
                <small>{{p.businessPointId ?? p.templatePointId}}　{{p.businessPointId ? p.templatePointId ? '继承' : '扩展' : ''}}</small>
              </span>
              <template v-if="p.businessPointId">
                <span v-if="p.binding">{{p.binding.deviceId}} / {{p.binding.fieldPath}}
                  <small>{{p.binding.acquisitionPointId}} · 绑定修订 {{p.binding.bindingRevision}}</small>
                  <small>{{p.binding.stream.sourceInstanceId}} / {{p.binding.stream.streamId}} · 流 {{p.binding.stream.streamRevision}} / 解析 {{p.binding.stream.parserRevision}}</small>
                </span>
                <span v-else class="danger">未绑定采集点</span>
                <span v-if="preset && mismatch(p,preset)" class="danger">{{mismatch(p,preset)}}</span>
                <div v-else class="point-actions">
                  <button v-if="!preset&&!context" class="text-button" @click="open('activity',current,p)">影响与订阅</button>
                  <button v-if="data.writable" @click="bind(current,p)">{{p.binding ? '换绑' : '绑定'}}</button>
                </div>
              </template>
            </div>
          </template>
        </template>
      </section>
    </div>
    <dialog ref="dialog" :class="{wide:['tree','directory','list','picker','activity','metering'].includes(form?.kind)}" @cancel.prevent="close">
      <MeteringEditor v-if="form?.kind==='metering'" :api="api" :target="form.item" :data="data"
        @busy="busy=$event" @updated="refreshAfterEdit=true" @close="close" @bind="locateBinding" @denied="denyResource"/>
      <PointActivity v-else-if="form?.kind==='activity'" :api="api" :asset="form.item" :point="form.point"
        :directory-revision="data.directoryRevision" @close="close"/>
      <DirectoryTree v-else-if="form?.kind==='directory'" :data="data" :api="api" :initial="current"
        @busy="busy=$event" @updated="data=$event; checked=changed=null; notice=''" @cancel="close"
        @failed="(cause,writing)=>fail(cause,writing)"/>
      <AssetTree v-else-if="form?.kind==='tree'" :data="data" :initial="tab==='assets' ? id : ''" @cancel="close"/>
      <PointPicker v-else-if="form?.kind==='picker'" :client="client" :space="space" :single-directory="data"
        @select="locatePoint" @cancel="close"/>
      <BindingList :assets="api" v-else-if="form?.kind==='list'" :data="data" :busy="busy" :progress="progress"
        @submit="applyList" @cancel="close" @denied="fail"/>
      <BindingForm v-else-if="form?.kind==='bindings'" :asset="form.item" :point="form.point" :busy="busy"
        :preset="preset" :source="context?.source ?? source" @submit="load" @cancel="close" @denied="fail"/>
      <AssetEditor v-else-if="form" :kind="form.kind" :current="form.item" :data="data" :busy="busy" @submit="load" @cancel="close"/>
      <p v-if="busy && form?.kind!=='list'" role="status">{{form?.kind==='directory' ? '正在核对目录和修订…' : '正在保存并核对修订…'}}</p>
    </dialog>
  </section>
</template>

<style scoped>
.asset-panel{max-width:1440px;margin:auto;min-width:0;overflow-wrap:anywhere}
.asset-panel:not(.embedded){padding:var(--gap)}
.asset-panel h1{margin:0}
.point-actions{display:flex;align-items:center;gap:6px;flex-wrap:wrap;justify-content:flex-end}
.asset-grid{display:grid;grid-template-columns:minmax(260px,29%) minmax(0,1fr);gap:var(--gap);align-items:start}
.asset-grid.single{grid-template-columns:minmax(0,1fr)}
.asset-grid>aside,.detail{background:var(--surface);border:1px solid var(--line);border-radius:8px;padding:var(--gap);min-width:0}
.switch{display:flex;margin-bottom:14px}
.switch button{flex:1;border:none;border-radius:0;border-bottom:2px solid var(--line);background:none;padding-inline:5px}
.switch [aria-pressed=true]{color:var(--cyan);border-color:currentColor;font-weight:700}
.create{margin-top:16px;width:100%}
.asset-panel :deep(.asset-line){display:grid;grid-template-columns:1fr 1.2fr minmax(70px,auto);gap:12px;align-items:center;
  border-top:1px solid var(--line);padding:var(--row) 0}
.asset-panel :deep(.asset-line small){display:block}
.asset-panel :deep(.asset-line strong){color:var(--cyan)}
.asset-grid>aside :deep(.object-choice){grid-template-columns:minmax(0,1fr) minmax(0,auto)}
dialog{width:min(600px,94vw);max-height:90dvh}
dialog.wide{width:min(990px,96vw);overflow-wrap:anywhere}
@media(max-width:850px){
  .asset-grid{grid-template-columns:minmax(0,1fr);gap:12px}
  aside :deep(.object-results){max-height:24dvh}
  .asset-panel:not(.embedded),.asset-grid>aside,.detail,dialog{padding:12px}
  .asset-panel :deep(.asset-line){grid-template-columns:minmax(0,1fr) auto;gap:6px}
  .asset-panel :deep(.asset-line span:first-child){grid-column:1/-1}
  .asset-panel :deep(button){min-height:44px}
}
</style>
