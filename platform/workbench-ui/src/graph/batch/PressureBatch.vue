<script setup>
import {computed, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {AssetApi} from '../../api/asset-api.js';
import {AcquisitionApi} from '../../api/acquisition-api.js';
import {validId} from '../../acquisition/stream.js';
import {canonicalWireValue} from '../../preview/wire-values.js';
import BindingForm from '../../assets/BindingForm.vue';
import {pressureGroups,buildScope,settingsFrom,effectivePeriod,periods,findPeer,checkRepair,
  targetsFor,createGroups,sameMembers} from './pressure-scope.js';

const props = defineProps({client:Object,space:String,draft:Object,active:Boolean,ready:Boolean});
const emit = defineEmits(['apply','binding']);
const assets = new AssetApi(props.client,props.space);
const acquisition = new AcquisitionApi(props.client,props.space);
const dialog = ref(), directory = shallowRef(), base = shallowRef(), busy = ref(false);
const selected = ref([]), excluded = ref(new Set()), split = ref(false), settings = ref(settingsFrom());
const error = ref(''), note = ref(''), filter = ref(''), search = ref(''), repair = shallowRef();
const review = ref(false), prefix = ref(''), results = ref([]), confirmed = ref(false);
const replacements = ref(new Map());
const saved = computed(() => base.value?.editor.pressureScope);
const groups = computed(() => directory.value ? pressureGroups(directory.value) : []);
const picked = list => list.filter(g => selected.value.includes(g.groupId));
const chosen = computed(() => picked(groups.value));
const model = list => buildScope(picked(list),split.value,excluded.value,settings.value,saved.value);
const report = computed(() => model(groups.value));
const scope = computed(() => report.value.scope);
const targets = computed(() => targetsFor(scope.value,prefix.value).map(t =>
  ({...t,original:t.id,id:replacements.value.get(t.id) ?? t.id})));
const invalidTargets = computed(() => !validId(prefix.value) || targets.value.some(t => !validId(t.id)) ||
  new Set(targets.value.map(t => t.id)).size !== targets.value.length);
const status = t => results.value.find(r => r.id === t.id)?.status;
const remaining = computed(() => targets.value.filter(t => status(t) !== '已确认'));
const unknown = computed(() => results.value.some(r => r.status === '待查证'));
const visible = computed(() => report.value.rows.filter(r =>
  (!filter.value || (filter.value === 'issues' ? r.issue : r.groupId === filter.value)) &&
  r.id.toLowerCase().includes(search.value.trim().toLowerCase()))
  .sort((a,b) => Number(!!b.issue)-Number(!!a.issue)));
const period = row => effectivePeriod(settings.value,row.groupId,row.id);
const periodText = row => period(row).seconds+' 秒 · '+period(row).source;
const ids = values => values.length <= 6 ? values.join('、') : values.slice(0,3).join('、')+' 等 '+values.length+' 台';
let epoch = 0;
const current = token => token === epoch && props.active && props.draft === base.value && dialog.value?.open;
function clear() {
  epoch++;
  busy.value = false;
  directory.value = repair.value = base.value = null;
  results.value = [];
  replacements.value.clear();
  error.value = note.value = '';
  review.value = confirmed.value = false;
}
watch(() => [props.active,props.draft],() => {
  if (dialog.value?.open && (!props.active || props.draft !== base.value)) dialog.value.close();
});
onBeforeUnmount(clear);

async function work(fn, message) {
  if (busy.value) return;
  const token = ++epoch;
  busy.value = true;
  error.value = note.value = '';
  try {
    await fn(() => current(token));
  } catch (cause) {
    if (!current(token)) return;
    if ([401,403].includes(cause.status)) {
      clear();
      error.value = '目录访问权限已失效。请重新连接后核对原操作。';
    } else error.value = message;
  } finally {
    if (current(token)) busy.value = false;
  }
}
function load() {
  directory.value = null;
  filter.value = '';
  work(async live => {
    const fresh = await assets.read();
    if (!live()) return;
    directory.value = fresh;
    selected.value = selected.value.filter(id => fresh.groups.some(g => g.groupId === id));
    excluded.value.clear();
    confirmed.value = false;
  },'目录读取失败，请重新预检。');
}
function open() {
  clear();
  base.value = props.draft;
  selected.value = saved.value?.sources?.map(g => g.id) ?? [];
  split.value = saved.value?.split ?? false;
  settings.value = settingsFrom(saved.value);
  prefix.value = search.value = filter.value = '';
  dialog.value.showModal();
  load();
}
function locate(row) {
  work(async live => {
    const preset = await findPeer(acquisition,row);
    if (live()) repair.value = {row,preset};
  },'未能在同设备找到唯一兼容的采集点，请到业务资产核对。');
}
function bind(command) {
  work(async live => {
    emit('binding',{base:base.value});
    repair.value = directory.value = null;
    const receipt = await assets.change(command);
    const fresh = await assets.read();
    if (!live()) return;
    if (!checkRepair(fresh,command,receipt)) throw new Error();
    directory.value = fresh;
    note.value = command.body.businessPointId+' 已补绑，原生产范围未变。请复核新增对象。';
  },'补绑未确认，请重新预检并核对原绑定，勿重复提交。');
}
function toggle(id) {
  if (excluded.value.has(id)) excluded.value.delete(id);
  else excluded.value.add(id);
}
function setGroup(id,event) {
  const value = event.target.value;
  if (value) settings.value.groups.set(id,Number(value));
  else settings.value.groups.delete(id);
}
function setPump(id,event) {
  const value = event.target.value;
  if (value) settings.value.pumps.set(id,value === 'default' ? value : Number(value));
  else settings.value.pumps.delete(id);
}
function verify(fresh) {
  const checked = model(pressureGroups(fresh));
  return checked.allowed && canonicalWireValue(checked.scope) === canonicalWireValue(scope.value);
}
function back() {
  results.value = [];
  replacements.value.clear();
  prefix.value = '';
  review.value = confirmed.value = false;
  error.value = '';
  load();
}
function replaceId(target,event) {
  confirmed.value = false;
  replacements.value.set(target.original,event.target.value.trim());
}
function submitGroups() {
  if (!confirmed.value || invalidTargets.value || unknown.value || !props.ready) return;
  work(async live => {
    const rows = await createGroups(assets,remaining.value,verify,live);
    if (!live()) return;
    results.value = [...results.value.filter(r => r.status === '已确认'),...rows];
    confirmed.value = false;
    emit('binding',{base:base.value});
  },'机组未全部确认，请在业务资产核对原组。');
}
function queryGroups() {
  work(async live => {
    const fresh = await assets.read();
    if (!live()) return;
    for (const row of results.value.filter(r => r.status === '待查证')) {
      const group = fresh.groups.find(g => g.groupId === row.id);
      const target = targets.value.find(t => t.id === row.id);
      if (group?.revision === '1' && sameMembers(group,target) && verify(fresh))
        Object.assign(row,{status:'已确认',revision:group.revision});
      else error.value = '未读到完全一致的机组和来源，请到业务资产核对。';
    }
  },'查证失败，请按原组 ID 重新查证。');
}
function apply() {
  if (!report.value.allowed || !props.ready || (results.value.length && (invalidTargets.value || remaining.value.length))) return;
  work(async live => {
    const fresh = await assets.read();
    if (!live()) return;
    if (!verify(fresh) || results.value.some(r => {
      const group = fresh.groups.find(g => g.groupId === r.id);
      return group?.revision !== r.revision || !sameMembers(group,targets.value.find(t => t.id === r.id));
    })) throw new Error();
    const productionGroups = results.value.length ? targets.value.map(t => ({id:t.id,revision:'1'})) : [];
    const pressureScope = {...scope.value,productionGroups};
    const editor = JSON.parse(canonicalWireValue({...base.value.editor,pressureScope}));
    emit('apply',{base:base.value,change:{editor}});
    dialog.value.close();
  },'来源、绑定或生产组有变化，或方案超过草稿容量。请返回重新预检。');
}
</script>

<template>
  <button class="secondary" :disabled="!ready" @click="open">批量应用</button>
  <Teleport to="body">
    <dialog ref="dialog" aria-labelledby="batch-heading" @close="clear" @cancel="busy && $event.preventDefault()">
      <header class="section-heading">
        <h2 id="batch-heading">压差生产范围</h2>
        <button class="text-button" :disabled="busy" @click="dialog.close()">关闭</button>
      </header>
      <p class="muted">{{draft.title}} · 修订 {{draft.revision}}　生产用进出口配对，消费组保留直报。</p>
      <p v-if="busy" role="status">正在核对目录与修订…</p>
      <p v-if="error" role="alert" class="error">{{error}}</p>
      <p v-if="note" role="status" class="notice">{{note}}</p>
      <BindingForm v-if="repair" :asset="repair.row.asset" :point="repair.row.missing"
        :preset="repair.preset" :source="repair.row.peer.stream" :busy="busy" @submit="bind" @cancel="repair=null"/>
      <button v-else-if="!directory && !busy && base" @click="load">重新预检</button>
      <fieldset v-else-if="directory" :disabled="busy">
        <template v-if="!review">
          <div class="section-heading">
            <h3>选择来源机组</h3>
            <button class="text-button" @click="load">重新预检</button>
          </div>
          <p v-if="!groups.length">暂无授权机组，请先在业务资产中维护成员。</p>
          <div class="sources">
            <div v-for="g in groups" :key="g.groupId" class="line">
              <label><input type="checkbox" v-model="selected" :value="g.groupId" @change="filter=''; excluded.clear()">
                <strong>{{g.groupId}}</strong> · {{g.rows.length}} 台</label>
              <span>{{g.rows.filter(r=>!r.issue).length}} 台符合</span>
              <select :aria-label="g.groupId+' 机组周期'" :disabled="!selected.includes(g.groupId)"
                :value="settings.groups.get(g.groupId) ?? ''" @change="setGroup(g.groupId,$event)">
                <option value="">方案默认 15 秒</option>
                <option v-for="s in periods" :key="s" :value="s">机组 {{s}} 秒</option>
              </select>
            </div>
          </div>
          <template v-if="chosen.length">
            <p class="summary" aria-live="polite">共 {{report.rows.length}} 台　<strong>{{report.ready.length}} 台符合</strong>
              <span>待处理 {{report.blocked.length}} 台 · 排除 {{scope.excluded.length}} 台</span>
            </p>
            <p v-if="report.duplicates.length" class="error" role="alert">重复成员 {{ids(report.duplicates)}}，请调整来源机组。</p>
            <div class="actions filters">
              <input type="search" v-model.trim="search" aria-label="筛选泵" placeholder="查找泵编号">
              <select v-model="filter" aria-label="查看范围">
                <option value="">全部成员</option><option value="issues">仅异常</option>
                <option v-for="g in chosen" :key="g.groupId" :value="g.groupId">{{g.groupId}}</option>
              </select>
            </div>
            <div class="pumps" tabindex="0" aria-label="逐泵预检">
              <p v-if="!visible.length">没有匹配的泵。</p>
              <div class="line" v-for="row in visible" :key="JSON.stringify([row.groupId,row.id])"
                :class="{problem:row.issue&&!excluded.has(row.id)}">
                <div><strong>{{row.id}}</strong> · {{row.groupId}}
                  <small>{{excluded.has(row.id)?'已排除 · ':''}}{{row.issue || row.pair.map(p=>p.binding.acquisitionPointId).join(' / ')}}</small>
                </div>
                <template v-if="!excluded.has(row.id)">
                  <button v-if="row.missing && directory.writable" @click="locate(row)">快捷补绑</button>
                  <template v-else-if="!row.issue">
                    <span>{{periodText(row)}}</span>
                    <select :aria-label="row.id+' 周期'" :value="settings.pumps.get(row.id) ?? ''"
                      @change="setPump(row.id,$event)">
                      <option value="">清除覆盖</option><option value="default">恢复默认</option>
                      <option v-for="s in periods" :key="s" :value="s">覆盖 {{s}} 秒</option>
                    </select>
                  </template>
                </template>
                <button class="text-button" @click="toggle(row.id)">{{excluded.has(row.id)?'恢复':'排除'}} {{row.id}}</button>
              </div>
            </div>
            <div class="actions">
              <label><input type="radio" v-model="split" :value="false">统一一份</label>
              <label><input type="radio" v-model="split" :value="true">按机组拆分</label>
              <button class="primary" :disabled="!report.allowed" @click="review=true">核对 {{scope.plans.length}} 份方案</button>
            </div>
          </template>
        </template>
        <template v-else>
          <p class="summary">生产 {{scope.members.length}} 台 · {{scope.members.length*2}} 项绑定
            <span>消费 {{chosen.map(g=>g.rows.length).join(' / ')}} 台</span></p>
          <p>排除 {{ids(scope.excluded)||'无'}}。仅补绑不会扩围。</p>
          <details v-for="p in scope.plans" :key="p.source || ''">
            <summary>{{p.source || '统一范围'}} · {{p.members.length}} 台　{{periods.map(s=>s+' 秒 '+scope.members.filter(m=>(!p.source||m.groupId===p.source)&&m.seconds===s).length+' 台').join(' / ')}}</summary>
            <p>{{p.members.join('、')}}</p>
          </details>
          <details v-if="saved" open>
            <summary>与草稿相比，新增 {{report.added.length}} 台，移出 {{report.removed.length}} 台，变化 {{report.changed.length}} 台</summary>
            <p v-if="report.added.length">新增　{{report.added.join('、')}}</p>
            <p v-if="report.removed.length">移出　{{report.removed.join('、')}}</p>
            <p v-if="report.changed.length">变化　{{report.changed.join('、')}}</p>
            <p v-if="saved.productionGroups?.length">原生产组 {{saved.productionGroups.map(g=>g.id).join('、')}} 保持不变。</p>
          </details>
          <section v-if="directory.writable">
            <h3>新建生产机组</h3>
            <p>可选。仅写入资产成员，不改来源组。逐组提交，已写入的机组不会随草稿撤销。</p>
            <input aria-label="生产组 ID 前缀" placeholder="生产组 ID 前缀" v-model.trim="prefix" :disabled="!!results.length" @input="confirmed=false">
            <template v-if="prefix">
              <p v-for="t in targets" :key="t.original">
                {{t.id}} · {{t.members.length}} 台　<strong>{{status(t) || '待创建'}}</strong>
                <input v-if="!unknown && ((replacements.has(t.original) && (invalidTargets || status(t)!=='已确认')) || ['已占用','修订冲突'].includes(status(t)))"
                  :aria-label="t.original+' 更换组 ID'" :value="t.id" @input="replaceId(t,$event)">
              </p>
              <p v-if="invalidTargets" role="alert">请使用不同的有效组 ID，长度不超过 128 个字符。</p>
              <p v-if="results.length" role="status">已确认 {{targets.length-remaining.length}} / {{targets.length}} 组。{{remaining.length?'请核对未完成的机组。':''}}</p>
              <button v-if="unknown" @click="queryGroups">查证原机组</button>
              <template v-else-if="remaining.length">
                <label><input type="checkbox" v-model="confirmed">确认新增以上未完成的生产组</label>
                <button :disabled="!confirmed || invalidTargets" @click="submitGroups">创建 {{remaining.length}} 个生产组</button>
              </template>
            </template>
          </section>
          <p class="muted">方案与周期随草稿保存，尚未发布，也不会改变运行中的规则。</p>
          <div class="actions">
            <button @click="back">返回预检</button>
            <button class="primary" :disabled="!!results.length && (invalidTargets || !!remaining.length)" @click="apply">确认范围并写入草稿</button>
          </div>
        </template>
      </fieldset>
    </dialog>
  </Teleport>
</template>

<style scoped>
dialog{width:min(830px,96vw);max-height:94dvh;padding:20px 24px;background:var(--surface);color:var(--ink);border:1px solid var(--line);border-radius:10px;overflow-wrap:anywhere}
dialog::backdrop{background:#071a3466}
h2,h3,p,.actions{margin:0}
p,section,.actions,details{margin-top:12px}
.section-heading{margin:0 0 6px}
fieldset{margin:12px 0 0}
label,.line,.summary{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
dialog fieldset label:has(input){display:flex;gap:6px;flex-wrap:nowrap}
.filters{justify-content:flex-start}
.line{border-block-end:1px solid var(--line);padding:7px 10px}
.line>:first-child{flex:1;min-width:135px}
.line select,.line button{min-height:32px;padding:5px 9px}
small{display:block;color:var(--muted)}
.summary{padding:12px;background:var(--tint);border-left:4px solid var(--cyan);font-size:16px}
.summary span{margin-left:auto;font-size:14px}
.sources,.pumps{max-height:18dvh;overflow:auto}
.pumps{max-height:32dvh;margin:10px 0;border-block:1px solid var(--line)}
.problem{background:var(--warning)}
.problem small{color:var(--amber)}
.actions{flex-wrap:wrap}
.actions .primary{margin-left:auto}
section{padding:15px;background:var(--raised)}
section input,section button,section label{margin-top:10px}
@media(max-width:600px){
  dialog{padding:14px}
  .line{gap:5px;padding:8px 4px}
  .line>:first-child{min-width:105px}
  .line select{font-size:13px}
  .summary span{margin-left:0}
  .pumps .line>div{flex-basis:100%}
  .filters input{min-width:0;width:50%}
  .actions{gap:6px;justify-content:flex-start}
  .actions .primary{padding:6px 9px}
  .sources .line{display:grid;grid-template-columns:1fr auto}
  .sources .line span{font-size:12px}
  .sources .line select{grid-column:2;grid-row:1/3}
  .sources label{padding:0}
}
</style>
