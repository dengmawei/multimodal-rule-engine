<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {LatestRead} from '../catalog/latest-read.js';
import {DebugApi} from '../api/debug-api.js';
import {debugKinds} from '../graph/debug-fixture.js';
import {debugVerdict,verdictLabel} from '../graph/trial-report.js';
import DebugFixtureEditor from './DebugFixtureEditor.vue';

const props = defineProps({client:{type:Object,required:true},space:{type:String,required:true},
  binding:{type:Object,default:null},editor:Object,active:Boolean});
const emit = defineEmits(['run-saved']);
const reads = new LatestRead();
const api = computed(() => new DebugApi(props.client,props.space));
const session = shallowRef(null), report = shallowRef(null), inputs = shallowRef(null);
const declared = shallowRef(null);
const verdict = computed(()=>report.value&&debugVerdict(report.value,
  declared.value?.id===report.value.session.requestId?declared.value.rows:null));
const pendingCreate = shallowRef(null), pendingCommands = new Map();
const lookupId = ref(''), lookupType = ref('session'), error = ref(''), busy = ref(''), editing = ref(false);
const retryCommand = shallowRef(null);
const labels = {...debugKinds,CREATED:'已创建',PREPARING:'准备中',RUNNING:'运行中',WAITING:'等待中',COMPLETED:'已完成',
  CANCELLING:'取消中',CANCELLED:'已取消',FAILED:'失败',UNKNOWN:'未知',PENDING:'待确认',PASS:'通过',
  FAIL:'未通过',PASSED:'通过',COMPLETE:'完整',INCOMPLETE:'不完整',PARTIAL:'部分完整',RELEASED:'已释放',
  HELD:'引用保留中',NOT_ACQUIRED:'尚未取得引用',NOT_STARTED:'尚未启动',NOT_APPLICABLE:'不适用',
  INCONCLUSIVE:'证据不足',NOT_EVALUATED:'尚未评估',NONE:'尚未持有引用',PACKAGE_REFERENCES:'等待包引用准备',
  FIXTURE_READY:'固定输入已就绪',INPUT_END_REQUIRED:'等待分片结束',CLOCK_APPLIED:'会话时钟已推进',
  SOURCE_SETTLED:'来源步骤已结算',ASYNC_RESPONSE_OR_CLOCK:'等待模拟响应或会话处理时间推进',
  ASYNC_SETTLEMENT:'等待异步请求结算',INPUT_SETTLEMENT:'等待已接纳输入结算',PACKAGE_RELEASE:'等待包引用释放',
  FRAME_SETTLEMENT:'等待运行帧结算',CAPTURE_DETAIL_TRUNCATED:'捕获明细受条数限制',RUN_NOT_READY:'运行尚未就绪',
  RUN_NOT_COMPLETED:'运行尚未完成',CONTINUOUS_FIXTURE_PREFIX:'持续输入仅覆盖本次固定样本'};
const term = value => labels[value] || value || '待确认';
const terminal = computed(() => ['COMPLETED','CANCELLED','FAILED','ABORTED'].includes(session.value?.phase));

function clearRead() {
  reads.invalidate();
  busy.value = '';
  error.value = '';
  inputs.value = null;
  report.value = null;
}
function deselect() {
  clearRead();
  session.value = null;
  retryCommand.value = null;
}
watch(() => props.binding, binding => {deselect(); editing.value = Boolean(binding);}, {flush:'sync'});
// 原请求可在原空间按身份查回。换空间或身份后不得携带旧样本、命令或授权回执。
watch([()=>props.space,()=>props.client],()=>{
  deselect();
  pendingCreate.value=null;
  declared.value=null;
  pendingCommands.clear();
  lookupId.value='';
  editing.value=false;
},{flush:'sync'});
watch(() => props.active, active => {if (!active) clearRead();}, {flush:'sync'});
onBeforeUnmount(deselect);

function observe(view) {
  session.value = view;
  retryCommand.value = pendingCommands.get(view.sessionId) || null;
  editing.value = false;
}
function reason(failure) {
  if (failure.code === 'DEBUG_NODE_PORT_CONTRACT_REJECTED') return '所选端口未通过规划，请核对样本来源、计算输入、输出与捕获端口。';
  if (failure.code === 'DEBUG_NODE_BOUNDARY_ROLE_INVALID') return '边界包的实际角色不匹配，请选择已登记的样本来源和捕获目标。';
  if (failure.code === 'DEBUG_SELECTED_OPERATOR_REQUIRED') return '单节点调试只支持计算节点，请选择计算节点或完整规则图。';
  if (failure.code === 'DEBUG_FIXTURE_INVALID') return '固定输入校验未通过，请检查步骤顺序、分片、时间与带类型的字段值。';
  if ([401,403].includes(failure.status)) return '当前账户无权读取或操作此项。';
  if (failure.status === 404) return '未找到原请求或会话，请核对身份。';
  if (failure.status === 409) return '当前状态与请求不一致，请查回原会话。' + (failure.code || '');
  if (!failure.status || failure.status >= 500) return '结果待确认，请按原身份查询或重试。' + (failure.code || '');
  return failure.code || failure.message || '请求未完成。';
}
function perform(label, work, accept, reject = (_failure) => {}) {
  clearRead();
  busy.value = label;
  return reads.run(work,value => {busy.value = ''; accept(value);},
    failure => {busy.value = ''; error.value = reason(failure); reject(failure);});
}

function create(spec) {
  props.editor?.recordTrial(null);
  pendingCreate.value = {id:crypto.randomUUID(),spec};
  // 只对本页刚提交的断言核对范围。查回历史会话不会自动读取受限的固定输入。
  declared.value={id:pendingCreate.value.id,rows:spec.fixture.expected.map(({recordKind,entity,field,occurrences})=>
    ({recordKind,entity,field,expectedOccurrences:occurrences}))};
  submitOriginal();
}
function submitOriginal() {
  const original = pendingCreate.value;
  if (!original) return;
  deselect();
  perform('正在创建会话',() => api.value.create(original.id,original.spec), view => {
    pendingCreate.value = null;
    observe(view);
  }, failure => {if (failure.status >= 400 && failure.status < 500) pendingCreate.value = null;});
}
function lookup(id = lookupId.value.trim(), byRequest = lookupType.value === 'request') {
  if (!id) return;
  deselect();
  perform('正在查回会话',() => api.value.lookup(id,byRequest),view => {
    if (pendingCreate.value?.id === view.requestId) pendingCreate.value = null;
    observe(view);
  });
}
function control(action, original = null) {
  const current = session.value;
  const intent = original || {action,command:{commandId:crypto.randomUUID(),expectedVersion:current.version}};
  pendingCommands.set(current.sessionId,intent);
  retryCommand.value = intent;
  perform('正在提交调试命令',() => api.value.action(current,intent.action,intent.command),view => {
    pendingCommands.delete(current.sessionId);
    observe(view);
  }, failure => {
    if (failure.status >= 400 && failure.status < 500) {
      pendingCommands.delete(current.sessionId);
      retryCommand.value = null;
    }
  });
}
function getReport() {
  const current = session.value;
  props.editor?.recordTrial({rechecking:current.sessionId});
  perform('正在读取报告',() => api.value.report(current),value => {
    if(value.session.version<current.version)throw new Error('RESPONSE_INVALID');
    observe(value.session);
    report.value = value;
    // 历史或包装图报告只供查看。当前契约的快照、计划、规则修订必须同时匹配。
    const {graphId,graphRevision,planFingerprint,selectedNodeId,snapshotDigest,sessionId,fixtureDigest}=value.session;
    const binding=props.binding;
    if(binding?.graphId===graphId&&binding.revision===graphRevision&&binding.snapshotDigest===snapshotDigest
      &&binding.planEvidence==='FROZEN_PLAN'&&binding.planFingerprint===planFingerprint&&!selectedNodeId){
      props.editor?.recordTrial({space:props.space,graphId,graphRevision,planFingerprint,selectedNodeId,
        sessionId,fixtureDigest,status:verdict.value.status});
    }
  });
}
function getInputs() {
  const current = session.value;
  perform('正在读取固定输入',() => api.value.inputs(current),value => {inputs.value = value;});
}
function formalRun() {
  const {graphId,graphRevision,planFingerprint} = session.value;
  const original = session.value.selectedNodeId ? session.value.originalPlanFingerprint : planFingerprint;
  if (original) emit('run-saved',{graphId,graphRevision,planFingerprint:original});
}
</script>

<template>
  <main class="graph-workbench debug-workspace">
    <div class="graph-header"><div><h1>隔离调试</h1><p class="muted">从已保存的规则修订创建会话，或按原身份查回进度。</p></div></div>
    <form class="debug-card debug-row" aria-label="查回隔离调试" @submit.prevent="lookup()">
      <label>查回方式<select v-model="lookupType"><option value="session">会话 ID</option><option value="request">创建请求 ID</option></select></label>
      <label>查回标识<input v-model="lookupId" maxlength="128" required></label>
      <button class="secondary">查回调试</button>
    </form>
    <div v-if="pendingCreate" class="notice">
      <span>创建请求 <code>{{ pendingCreate.id }}</code></span>
      <button class="text-button" @click="lookup(pendingCreate.id,true)">查询原调试请求</button>
      <button class="text-button" :disabled="Boolean(busy)" @click="submitOriginal()">重试原调试请求</button>
    </div>
    <p v-if="busy" role="status">{{ busy }}…</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <DebugFixtureEditor v-if="binding && editing" :key="binding.graphId+'@'+binding.revision"
      :binding="binding" :space="space" :client="client" :busy="Boolean(busy || pendingCreate)" @submit="create"/>
    <button v-else-if="binding && !pendingCreate" class="secondary" @click="deselect(); editing=true">按已选修订新建调试</button>
    <p v-if="!binding && !session" class="muted">在规则编排的契约报告中选择「调试此修订」。</p>
    <section v-if="session" class="debug-card" aria-label="调试会话">
      <div class="graph-header"><h2>调试会话</h2><span class="graph-pill">{{ term(session.phase) }}</span></div>
      <dl class="debug-meta">
        <dt>会话 ID</dt><dd>{{ session.sessionId }}</dd><dt>创建请求 ID</dt><dd>{{ session.requestId }}</dd>
        <dt>固定规则</dt><dd>{{ session.graphId }} · 修订 {{ session.graphRevision }}</dd>
        <dt>调试范围</dt><dd>{{ session.selectedNodeId ? '单节点 · '+session.selectedNodeId : '完整规则图' }}</dd>
        <dt>已推进位置</dt><dd>{{ session.driverCursor }} · 会话版本 {{ session.version }}</dd>
        <dt>会话处理时间</dt><dd>{{ session.clockMillis == null ? '未设置' : session.clockMillis + ' 毫秒' }}</dd>
        <dt>运行范围</dt><dd>{{ session.runScope || '尚无已确认的运行范围' }}</dd>
        <dt>启动操作</dt><dd>{{ session.operationId || '待确认' }}</dd>
        <dt>引用释放</dt><dd>{{ term(session.releaseState) }}</dd>
        <template v-if="session.waitReason"><dt>等待原因</dt><dd>{{ term(session.waitReason) }}</dd></template>
      </dl>
      <details><summary>可复现依据</summary><dl class="debug-meta">
        <dt>图快照摘要</dt><dd>{{ session.snapshotDigest }}</dd><dt>{{ session.selectedNodeId ? '包装图计划摘要' : '冻结计划摘要' }}</dt><dd>{{ session.planFingerprint }}</dd>
        <dt>输入夹具摘要</dt><dd>{{ session.fixtureDigest }}</dd><dt>调试规格摘要</dt><dd>{{ session.specDigest }}</dd>
      </dl><p>复跑使用固定修订、计划、样本与受控响应。会话从独立状态开始。</p></details>
      <div class="debug-row debug-actions">
        <button class="primary" :disabled="Boolean(busy || retryCommand || terminal)" @click="control('advance')">推进一步</button>
        <button class="secondary" :disabled="Boolean(busy || terminal)" @click="control('cancel')">取消调试</button>
        <button v-if="retryCommand" class="secondary" :disabled="Boolean(busy)" @click="control(retryCommand.action,retryCommand)">重试原调试命令</button>
        <button class="secondary" @click="lookup(session.sessionId,false)">刷新会话</button>
        <button class="secondary" :disabled="Boolean(busy)" @click="getReport">查看调试报告</button>
        <button class="text-button" :disabled="Boolean(busy)" @click="getInputs">查看固定输入</button>
        <button v-if="!session.selectedNodeId || session.originalPlanFingerprint" class="text-button" @click="formalRun">从此图修订准备正式运行</button>
      </div>
      <section v-if="inputs" aria-label="已授权的固定输入"><h3>已授权的固定输入</h3><pre>{{ JSON.stringify(inputs,null,2) }}</pre></section>
    </section>
    <section v-if="report" class="debug-card" aria-label="调试报告"><h2>调试报告</h2>
      <p v-if="report.session.selectedNodeId">报告范围为节点 {{ report.session.selectedNodeId }} 及所选输入、捕获端口。原规则图需单独验证。</p>
      <p class="notice" v-if="verdict.gaps.length">{{verdict.gaps.join('、')}}。已观察次数仅作下界。</p>
      <p v-if="declared?.id!==report.session.requestId" class="muted">查回的报告仅核对服务端列出的断言。原样本需单独授权查看。</p>
      <dl class="debug-meta"><dt>执行状态</dt><dd>{{ term(report.execution) }}</dd>
        <dt>断言结果</dt><dd><strong>{{verdictLabel[verdict.status]}}</strong></dd><dt>业务完整性</dt><dd>{{ term(report.businessCompleteness) }}</dd>
        <dt>采集完整性</dt><dd>{{ term(report.captureCompleteness) }}</dd></dl>
      <h3>持久化证据</h3><dl class="debug-meta">
        <dt>来源已接管</dt><dd>{{ report.evidence?.admitted ?? '未取得证据' }}</dd>
        <dt>来源已结算</dt><dd>{{ report.evidence?.settled ?? '未取得证据' }}</dd>
        <dt>已提交帧</dt><dd>{{ report.evidence?.committedFrames ?? '未取得证据' }}</dd>
        <dt>恢复已确认帧</dt><dd>{{ report.evidence?.confirmedFrames ?? '未取得证据' }}</dd>
        <dt>持有引用</dt><dd>{{ report.evidence?.heldReferences ?? '未取得证据' }}</dd>
        <dt>已释放引用</dt><dd>{{ report.evidence?.releasedReferences ?? '未取得证据' }}</dd></dl>
      <p>服务端记录 {{ report.totalEffects }} 条效果，当前展示 {{ report.effects.length }} 条。</p>
      <p v-if="report.truncated" class="notice">捕获明细已截断。</p>
      <ul v-if="report.limitations.length"><li v-for="(limit,index) in report.limitations" :key="index">{{ term(limit) }}</li></ul>
      <h3 v-if="report.assertions.length">断言明细</h3>
      <div v-for="(row,index) in report.assertions" :key="index" class="graph-result-row">{{ row.recordKind }} · {{ row.entity }} · {{ row.field }}
        <span>期望 {{ row.expectedOccurrences }} 次 · 已确认 {{ row.observedOccurrences ?? '未知' }} 次</span><strong>{{verdictLabel[verdict.rows[index]]}}</strong></div>
      <details v-for="row in report.effects" :key="row.effectId"><summary>{{ row.nodeId || '来源节点未知' }} · {{ term(row.trigger) }} · {{ row.effectId }}</summary>
        <pre>{{ row.eventPayload ?? '服务端未返回载荷。' }}</pre></details>
    </section>
  </main>
</template>
<style>
.debug-workspace{max-width:1100px}.debug-card{min-width:0;margin:12px 0;padding:18px;background:var(--surface);border:1px solid var(--line);border-radius:8px}
.debug-workspace h2{font-size:18px;margin:0 0 12px}.debug-workspace h3{font-size:15px;margin:18px 0 9px}
.debug-workspace fieldset{border:0;padding:0;margin:0;min-width:0}.debug-row{display:flex;align-items:end;gap:10px;flex-wrap:wrap}
.debug-fields{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(210px,100%),1fr));gap:10px}
.debug-steps{padding-left:24px}.debug-steps li,.debug-assert{border-top:1px solid var(--line);padding:10px 0}.debug-steps .debug-row{margin-bottom:8px}
.debug-actions,.debug-submit{margin-top:14px}.debug-meta{display:grid;grid-template-columns:max-content minmax(0,1fr);gap:8px 16px}
.debug-meta dt{color:var(--muted)}.debug-meta dd{margin:0;overflow-wrap:anywhere}.debug-workspace pre{max-height:28rem;overflow:auto;white-space:pre-wrap;overflow-wrap:anywhere}
.debug-workspace summary{cursor:pointer;overflow-wrap:anywhere}.debug-workspace details{margin:10px 0}
@media(max-width:620px){.workbench-nav{gap:7px;flex-wrap:wrap}.debug-card{padding:12px}.debug-meta{gap:8px}}
</style>
