<script setup>
import {computed, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {ScenarioApi, draftRequest, inRange} from '../api/scenario-api.js';
import {LatestRead} from '../catalog/latest-read.js';
import {useWorkspace} from '../shell/workspace.js';
import ObjectList from '../shared/ObjectList.vue';
import StateLabel from '../shared/StateLabel.vue';
import {createCommand} from '../shared/command.js';
import {readFailure} from '../shared/interaction.js';

const props = defineProps({editor:Object});
const emit = defineEmits(['locate']);
const {client, space, access, signal, route, navigate} = useWorkspace();
const api = new ScenarioApi(client, space);
const active = computed(() => route.value.view === 'scenarios');
const latest = new LatestRead();
const phase = ref('LOADING');
const missingEndpoint = ref(false);
const items = shallowRef([]);
const title = ref('');
const command = shallowRef(null);
const receipt = shallowRef(null);
const openError = ref('');
const opening = ref(false);
const disabling = ref(false);
const confirmDisable = ref(false);
const values = ref(new Map());
const choices = computed(() => items.value.map(row => ({
  id:row.templateId, revision:row.currentRevision, label:row.name, disabledTemplate:row.state === 'DISABLED',
  detail:[row.state==='DISABLED'?'已停用':'可套用', ...row.revisions.flatMap(v=>v.inputs.map(i=>i.label))].join(' ')
})));
const selected = computed(() => items.value.find(row => row.templateId === route.value.scenario));
const version = computed(() => selected.value?.revisions.find(row => row.revision === route.value.templateRevision));
const copy = computed(() => route.value.copyFrom && ({
  graphId:route.value.copyFrom, revision:route.value.copyRevision
}));
const copyMatches = computed(() => !copy.value || (
  props.editor?.currentGraph === copy.value.graphId && props.editor.currentRevision === copy.value.revision &&
  props.editor.sourceTarget?.scenario === route.value.scenario &&
  props.editor.sourceTarget.templateRevision === route.value.templateRevision
));
const canApply = computed(() => active.value && version.value && selected.value.state === 'ACTIVE' &&
  access.graphWrite && props.editor?.canSwitch && copyMatches.value && !command.value && !confirmDisable.value);
const overrides = computed(() => Array.from(values.value, ([id,value]) => ({id,value})));
const allowed = computed(() => canApply.value && title.value.trim() &&
  version.value.parameters.every(p => !values.value.has(p.id) || inRange(p.range, values.value.get(p.id))));
const canDisable = computed(() => selected.value?.canDisable && selected.value.state === 'ACTIVE' &&
  !command.value && !copy.value);

function read() {
  items.value = [];
  phase.value = 'LOADING';
  missingEndpoint.value = false;
  void latest.run(() => api.directory(), rows => {
    items.value = rows;
    phase.value = 'READY';
  }, error => {
    phase.value = readFailure(error);
    missingEndpoint.value = error.status === 404;
  });
}
watch(active, visible => {
  if (visible) read();
  else {
    latest.invalidate();
    items.value = [];
  }
}, {immediate:true});
watch(route, () => { title.value = ''; openError.value = ''; });
watch([version,copy], () => { values.value.clear(); confirmDisable.value = false; });
function selectRevision(event) {
  select(selected.value.templateId, event.target.value);
}
function changeOverride(param, event) {
  if (event.target.type !== 'checkbox') values.value.set(param.id,event.target.value);
  else if (event.target.checked) values.value.set(param.id,param.defaultValue);
  else values.value.delete(param.id);
}
function defaultLabel(param) {
  if (!param.range) return param.defaultValue;
  return param.defaultValue.replace(/\B(?=(\d{3})+(?!\d))/g,' ') + ' ' + param.range.unit;
}
function select(scenario, templateRevision) {
  emit('locate', {scenario, templateRevision});
}

const refusals = {
  TEMPLATE_DISABLED:'模板已停用，不能新建草稿。',
  TEMPLATE_REVISION_NOT_FOUND:'找不到指定模板修订，请重新核对目录。',
  TEMPLATE_REVISION_CONFLICT:'当前模板修订已变化，请核对后再停用。',
  TEMPLATE_DISABLE_FORBIDDEN:'当前账户无权停用此模板。',
  TEMPLATE_PARAMETER_INVALID:'参数与此修订的声明不符，请核对范围。',
  GRAPH_REVISION_CONFLICT:'原规则已有更新，请回画布核对修订。',
  GRAPH_WRITE_FORBIDDEN:'当前账户无权创建草稿。',
  FORBIDDEN:'当前账户无权执行此操作。'
};

// 请求跨页由本次空间会话持有。查证失败和回执失配都不能解除原请求，也不自动切换画布。
function submit() {
  if (!allowed.value) return;
  const fixed = version.value;
  const input = draftRequest(crypto.randomUUID(), title.value, {
    templateId:selected.value.templateId, templateRevision:fixed.revision
  }, copy.value, overrides.value, fixed);
  execute(input, checking => checking ? api.query(input) : api.create(input, fixed));
}
function disable() {
  if (!canDisable.value || !confirmDisable.value) return;
  const {templateId,currentRevision} = selected.value;
  const input = {requestId:crypto.randomUUID(), templateId, currentRevision};
  confirmDisable.value = false;
  disabling.value = true;
  execute(input, checking => api.disable(input, checking));
}
function execute(input, request) {
  async function run(checking) {
    try {
      const result = await request(checking);
      if (signal.aborted) return;
      if (disabling.value) {
        if (active.value) read();
        return {requestId:input.requestId, phase:'CONFIRMED', message:'已停用模板 ' + input.templateId};
      }
      receipt.value = result;
      return {requestId:input.requestId, phase:'CONFIRMED', message:input.title};
    } catch (error) {
      if (!checking && [403,404,409,422].includes(error.status) && Object.hasOwn(refusals,error.code)) {
        if (active.value) read();
        return {requestId:input.requestId, phase:'REJECTED', message:refusals[error.code]};
      }
      throw error;
    }
  }
  command.value = createCommand({requestId:input.requestId, signal, timeoutMs:0,
    submit:() => run(false), verify:() => run(true)});
  command.value.submit();
}
function finish() {
  command.value?.dispose();
  command.value = null;
  receipt.value = null;
  disabling.value = false;
  values.value.clear();
  openError.value = '';
  title.value = '';
}
async function open() {
  if (!receipt.value || opening.value || !props.editor?.canSwitch) return;
  const target = route.value;
  const current = () => route.value === target && !signal.aborted;
  const result = receipt.value;
  opening.value = true;
  openError.value = '';
  try {
    if (await props.editor.openInstance(result,current)) {
      finish();
      navigate('graph',{graph:result.graphId,revision:result.resultRevision});
    } else if (current()) {
      openError.value = '无法核对草稿权限、来源或修订。请重试打开，或到空间规则按 ID 核对。';
    }
  } finally { opening.value = false; }
}
onBeforeUnmount(() => { latest.invalidate(); command.value?.dispose(); });
</script>

<template>
  <main v-if="active" class="scenarios">
    <aside>
      <div class="section-heading">
        <h2>场景模板</h2>
        <button class="text-button" :disabled="phase==='LOADING'" @click="read">刷新目录</button>
      </div>
      <ObjectList :scope="space" remember="scenarios" label="查找场景模板" :phase="phase" :items="choices"
        placeholder="名称、ID、输入角色或状态"
        :selected="selected ? {id:selected.templateId,revision:selected.currentRevision} : null"
        empty="此空间暂无场景模板。" @select="select($event.id,$event.revision)" @retry="read">
        <template #default="{item}">
          <span class="entry"><strong>{{item.label}}</strong><small>{{item.id}}</small></span>
          <small>{{item.disabledTemplate?'已停用':'当前 R'+item.revision}}</small>
        </template>
      </ObjectList>
    </aside>
    <section class="declarations">
      <p v-if="missingEndpoint" class="notice" role="alert">未找到场景模板目录接口，请核对工作台服务版本和代理路径。</p>
      <div v-if="command && phase!=='DENIED'" class="notice" role="status">
        <StateLabel :state="command.state.phase"/>　{{command.state.message}}
        <p>原请求 ID　<code>{{command.state.requestId}}</code></p>
        <template v-if="command.state.phase==='UNCONFIRMED'">
          <p>{{disabling?'停用':'创建'}}结果尚未确认。请查证原请求，避免重复提交。</p>
          <button class="secondary" @click="command.verify()">查证原请求</button>
        </template>
        <template v-if="receipt">
          <p>草稿 {{receipt.graphId}} · 修订 {{receipt.resultRevision}}　来源 {{receipt.templateId}} · R{{receipt.templateRevision}}</p>
          <button class="primary" :disabled="!editor?.canSwitch || opening" @click="open">打开独立草稿</button>
          <p v-if="openError" class="error" role="alert">{{openError}}</p>
        </template>
        <button v-if="['REJECTED','CONFIRMED'].includes(command.state.phase)" class="text-button"
          :disabled="opening" @click="finish">关闭回执</button>
      </div>
      <template v-if="version">
        <header class="section-heading">
          <div><h1>{{selected.name}}</h1><code>{{selected.templateId}}</code></div>
          <label>模板修订
            <select :value="version.revision" @change="selectRevision">
              <option v-for="v in selected.revisions" :key="v.revision" :value="v.revision">
                R{{v.revision}} · {{v.revision===selected.currentRevision?'当前':'历史'}}
              </option>
            </select>
          </label>
        </header>
        <p v-if="selected.state==='DISABLED'" class="notice">模板已停用。所有修订仅供查阅，已有规则不受影响。</p>
        <div v-else-if="canDisable" class="actions">
          <template v-if="confirmDisable">
            <p>停用 {{selected.templateId}}（当前 R{{selected.currentRevision}}）的全部修订？已有独立规则不受影响。</p>
            <button class="secondary" @click="confirmDisable=false">取消</button>
            <button class="secondary" @click="disable">确认停用全部修订</button>
          </template>
          <button v-else class="text-button" @click="confirmDisable=true">停用模板</button>
        </div>
        <p v-if="copy" class="notice">另存原规则 {{copy.graphId}} · 修订 {{copy.revision}}。选择其他模板或修订将退出另存。</p>
        <h3>输入角色</h3>
        <div class="definition" v-for="input in version.inputs" :key="input.id">
          <strong>{{input.label}}<small>{{input.id}}</small></strong><code>{{input.type}}</code><span>{{input.requirement}}</span>
        </div>
        <p v-if="!version.inputs.length" class="muted">无外部输入</p>
        <h3>可调参数</h3>
        <div class="definition" v-for="param in version.parameters" :key="param.id">
          <strong>{{param.label}}<small>{{param.id}}</small></strong><code>{{param.type}}</code>
          <span>默认 {{defaultLabel(param)}}<small>{{param.constraint}}</small>
            <small v-if="param.range">映射节点 {{param.range.nodeId}}</small>
            <label v-if="param.range && canApply && !copy" class="override">
              <input type="checkbox" :checked="values.has(param.id)"
                @change="changeOverride(param,$event)">
              覆盖{{param.label}}
            </label>
            <template v-if="param.range && canApply && values.has(param.id)">
              <input :aria-label="param.label+'覆盖值'" :value="values.get(param.id)" maxlength="20"
                @input="changeOverride(param,$event)"> {{param.range.unit}}
              <small v-if="!inRange(param.range,values.get(param.id))" class="error" role="alert">
                请输入 {{param.range.min}} 至 {{param.range.max}} 的整数。
              </small>
            </template>
          </span>
        </div>
        <p v-if="!version.parameters.length" class="muted">此修订没有可调参数</p>
        <h3>输出声明</h3>
        <div class="definition" v-for="output in version.outputs" :key="output.id">
          <strong>{{output.label}}<small>{{output.id}}</small></strong><code>{{output.type}}</code><span>{{output.description}}</span>
        </div>
        <p v-if="!version.outputs.length" class="muted">无外部输出</p>
        <footer v-if="selected.state==='ACTIVE'">
          <p v-if="!access.graphWrite">当前账户仅可查阅模板。</p>
          <p v-else-if="!copyMatches" role="alert">原规则或修订已变化，请从画布重新另存。</p>
          <p v-else-if="!editor?.canSwitch && !opening">请先回画布处理本地修改、暂存或未完成的请求。</p>
          <template v-else-if="!command && !confirmDisable">
            <p v-if="copy">另存「{{editor.ruleTitle}}」</p>
            <p class="muted">新规则独立编辑，不随模板升级。不继承写权、凭据或运行身份，输入与输出需重新核验。</p>
            <form @submit.prevent="submit">
              <label>独立规则名称<input v-model="title" maxlength="256" required placeholder="输入新规则名称"></label>
              <button class="primary" :disabled="!allowed">{{copy?'确认另存':'生成独立草稿'}}</button>
            </form>
          </template>
        </footer>
      </template>
      <p v-else-if="phase==='READY' && route.scenario" class="notice" role="alert">当前目录中未找到指定模板或修订，请重新选择。</p>
      <p v-else-if="phase==='READY' && items.length" class="muted">选择场景模板，查看各修订的输入、参数和输出。</p>
    </section>
  </main>
</template>

<style scoped>
.scenarios{display:grid;grid-template-columns:minmax(260px,28%) minmax(0,1fr);gap:var(--gap);padding:var(--gap);max-width:1440px;margin:auto;align-items:start}
aside,.declarations{min-width:0;padding:var(--gap);background:var(--surface);border:1px solid var(--line);border-radius:8px;overflow-wrap:anywhere}
.entry{grid-column:1/3}
small{display:block;font-weight:400}
h1{font-size:21px;margin:0}
h3{margin:22px 0 0;padding:6px 0;color:var(--muted);font-size:14px;border-bottom:1px solid var(--line)}
header code{color:var(--muted)}
header select{margin-left:10px}
.definition{display:grid;grid-template-columns:1fr 1fr 1.6fr;gap:10px;align-items:center;padding:var(--row) 0}
.definition+.definition{border-top:1px solid var(--line)}
.override{display:block;margin:5px 0}
.definition input:not([type=checkbox]){width:min(100%,150px)}
.definition code{color:var(--port);background:var(--port-bg);padding:2px 7px;justify-self:start;border-radius:4px}
footer{border-top:1px solid var(--line);margin-top:15px;padding-top:15px}
footer p:last-child{margin:0}
form{display:flex;flex-wrap:wrap;align-items:end;gap:12px}
form label{flex:1;min-width:min(210px,100%);font-size:13px}
form input{display:block;margin-top:5px;width:100%}
@media(max-width:850px){
  .scenarios{grid-template-columns:minmax(0,1fr)}
  aside :deep(.object-results){max-height:24vh}
  .definition{grid-template-columns:1fr auto}
  .definition span{grid-column:1/-1}
}
</style>
