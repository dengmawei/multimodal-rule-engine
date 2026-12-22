<script setup>
import {computed, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {identity} from '../preview/wire-values.js';
import {displayValue} from '../shared/interaction.js';
import {TimeRunApi, TimeRunMonitor, captureResult, discardLabels, phaseLabels, sourcePressureLabel, targetLabels, timestamp, waitLabels}
  from '../run/time-run.js';

const emit = defineEmits(['locate']);
const props = defineProps({client:{type:Object,required:true}, space:{type:String,required:true},target:Object,
  active:{type:Boolean,required:true}, preparedGraph:{type:Object,default:null}});
const api = new TimeRunApi(props.client, props.space);
const projection = shallowRef(null);
const monitor = new TimeRunMonitor(api, view => projection.value = view);
projection.value = monitor.state;
const selected = ref(''), request = ref(''), task = ref(''), limit = ref(20), local = ref('');
const owner = shallowRef(null), pending = shallowRef(null), selectedEffect = shallowRef(null);
const busy = ref(false), commandError = ref(''), unknown = ref(false);
let selectionRevision = 0;
const progress = computed(() => projection.value.progress);
const sourceRetention = computed(() => progress.value?.input.retention);
const currentSelectionLoading = computed(() => projection.value.loading && selected.value.trim() === projection.value.operation);
const effective = computed(() => projection.value.results?.effects.map(effect => ({effect, value:captureResult(effect)})) ?? []);
const canFinish = computed(() => projection.value.projected === 'CURRENT' && owner.value
  && owner.value.operationId === progress.value?.run.operationId
  && !['COMPLETED','FINISHED_HELD','ABORTED','STOPPED'].includes(progress.value.run.phase));
const knownErrors = {START_REQUEST_NOT_FOUND:'未找到此空间中的原运行。',
  TIME_OBSERVATION_PROFILE_UNSUPPORTED:'该运行使用其他执行模式。',
  TIME_INPUT_END_PENDING:'还有来源未结算输入结束标记。',
  TIME_EXECUTION_FINALIZATION_PENDING:'窗口收尾或恢复确认尚未完成。',
  TIME_EXECUTION_CAPTURE_PENDING:'还有已提交结果待捕获。',
  TIME_INPUT_SETTLEMENT_REQUIRED:'已接纳的输入需要先结算。',
  TIME_EXECUTION_RELEASE_PENDING:'资源释放仍在处理。',
  TIME_EXECUTION_CAPTURE_LIMIT:'结果捕获额度已满。',
  FINAL_PUBLICATION_TIME_OVERFLOW:'终结发布时间超出可表示范围。',
  SAMPLE_RESULT_READ_DISABLED:'当前环境未启用结果字段读取。',
  SAMPLE_RESULT_READ_FORBIDDEN:'当前账户没有结果读取权限。'};
const errorText = code => knownErrors[code] || '请求未确认，请按原操作查询。';

function remember(name, value) {
  if (props.active && !props.target.group) emit('locate',{...props.target,[name]:value});
}

async function open(operation = selected.value) {
  const selectedAt = ++selectionRevision;
  local.value = '';
  selectedEffect.value = null;
  try {
    selected.value = identity(operation.trim());
    remember('operation', selected.value);
    await monitor.load(selected.value, Number(limit.value));
  } catch {
    if (selectedAt === selectionRevision) local.value = '请输入有效的运行操作 ID 和查询条数。';
  }
}

function querySelected() {
  commandError.value = '';
  unknown.value = false;
  void open();
}

// 控制请求保留原身份。用户另行查询后，原请求的迟到结果不能切换当前操作或覆盖提示。
function selectedForCommand(revision, id) {
  return revision === selectionRevision && id === request.value.trim();
}

async function lookup() {
  if (busy.value) return;
  let id;
  try {id = identity(request.value.trim());}
  catch {commandError.value = '请输入有效的原启动请求 ID。'; return;}
  const selectedAt = selectionRevision;
  remember('runRequest', id);
  busy.value = true;
  commandError.value = '';
  try {
    const row = await api.request(id);
    if (!selectedForCommand(selectedAt, id)) return;
    if (row.requestId !== id) throw new Error('RUN_IDENTITY_MISMATCH');
    owner.value = row;
    if (pending.value?.requestId === id) pending.value = null;
    unknown.value = !!pending.value;
    await open(row.operationId);
  } catch (failure) {
    if (!selectedForCommand(selectedAt, id)) return;
    owner.value = null;
    commandError.value = failure.status === 403 ? '当前账户无权控制该运行。' : errorText(failure.code);
  } finally {
    busy.value = false;
  }
}

async function start() {
  if (busy.value || (!props.preparedGraph && !pending.value)) return;
  commandError.value = '';
  if (!pending.value) {
    try {
      pending.value = Object.freeze({requestId:crypto.randomUUID(), taskId:identity(task.value.trim()),
        ...props.preparedGraph});
    } catch {
      commandError.value = '请输入有效的任务 ID。';
      return;
    }
  }
  const command = pending.value;
  const selectedAt = selectionRevision;
  request.value = command.requestId;
  remember('runRequest', command.requestId);
  busy.value = true;
  try {
    const row = await api.start(command);
    if (!selectedForCommand(selectedAt, command.requestId)) return;
    if (row.requestId !== command.requestId) throw new Error('RUN_IDENTITY_MISMATCH');
    owner.value = row;
    pending.value = null;
    unknown.value = false;
    await open(row.operationId);
  } catch (failure) {
    if (!selectedForCommand(selectedAt, command.requestId)) return;
    unknown.value = !failure.status || failure.status >= 500;
    if (!unknown.value) pending.value = null;
    commandError.value = failure.status === 403 ? '当前账户无权启动运行。' : errorText(failure.code);
  } finally {
    busy.value = false;
  }
}

async function finish() {
  if (!canFinish.value || busy.value) return;
  const current = owner.value;
  const selectedAt = selectionRevision;
  busy.value = true;
  commandError.value = '';
  try {
    const report = await api.finish(current.requestId);
    if (!selectedForCommand(selectedAt, current.requestId)) return;
    if (report.runScope !== current.runScope) throw new Error('RUN_IDENTITY_MISMATCH');
    unknown.value = false;
    await open(current.operationId);
  } catch (failure) {
    if (!selectedForCommand(selectedAt, current.requestId)) return;
    unknown.value = !failure.status || failure.status >= 500;
    commandError.value = errorText(failure.code);
  } finally {
    busy.value = false;
  }
}

async function inspect(effect) {
  const operation = projection.value.operation;
  selectedEffect.value = {id:effect.effectId, loading:true};
  const ticket = selectedEffect.value;
  try {
    const detail = await api.deliveryEffect(operation, effect.effectId);
    if (ticket !== selectedEffect.value || projection.value.operation !== operation) return;
    if (detail.effectId !== effect.effectId || detail.unitId !== effect.unitId || detail.stageId !== effect.stageId
        || detail.stateSeq !== effect.stateSeq) throw new Error('RUN_EFFECT_IDENTITY_MISMATCH');
    selectedEffect.value = {id:effect.effectId, detail};
  } catch (failure) {
    if (ticket === selectedEffect.value) {
      selectedEffect.value = {id:effect.effectId, error:failure.status === 403 ? '没有交付凭证读取权限。' : '交付凭证暂不可查。'};
    }
  }
}

watch(() => props.preparedGraph, graph => {if (!pending.value && graph) task.value = graph.graphId;}, {immediate:true});
watch(() => props.active && !props.target.group, active => {
  // 正式运行与样例观察共用入口。离开时废弃旧读取，已发出的启动仍保留原请求供查证。
  if (!active) {
    selectionRevision++;
    selectedEffect.value = owner.value = null;
    monitor.clear();
    return;
  }
  selected.value = props.target.operation || '';
  request.value = props.target.runRequest || pending.value?.requestId || '';
  local.value = commandError.value = '';
  unknown.value = !!pending.value;
  const operation = props.target.operation;
  if (operation) void open(operation);
}, {immediate:true});
onBeforeUnmount(() => {selectionRevision++; monitor.clear();});
</script>

<template>
  <main class="run-workspace" aria-label="运行监控">
    <slot/>
    <template v-if="!target.group">
    <section class="run-panel">
      <h1 id="run-title">运行观察</h1>
      <form class="run-form" @submit.prevent="querySelected">
        <label>运行操作 ID <input v-model="selected" maxlength="128" autocomplete="off" required></label>
        <label>结果条数 <select v-model="limit"><option :value="1">1</option><option :value="20">20</option><option :value="100">100</option></select></label>
        <button class="primary" type="submit" :disabled="currentSelectionLoading">{{ currentSelectionLoading?'查询中…':'查询运行' }}</button>
      </form>
      <p v-if="local" role="alert" class="error">{{ local }}</p>
      <details :open="Boolean(preparedGraph) || undefined">
        <summary>启动与收尾</summary>
        <p v-if="pending" class="muted">原启动请求 {{ pending.requestId }} · 草稿修订 {{ pending.graphRevision }} · 任务 {{ pending.taskId }}</p>
        <p v-else-if="preparedGraph" class="muted">本次启动绑定已保存的修订 {{ preparedGraph.graphRevision }}。</p>
        <form v-if="preparedGraph || pending" class="run-form" @submit.prevent="start">
          <label>任务 ID <input v-model="task" maxlength="128" required :disabled="Boolean(pending)"></label>
          <button class="secondary" type="submit" :disabled="busy">{{ pending?'重试原启动':'提交启动请求' }}</button>
        </form>
        <form class="run-form" @submit.prevent="lookup">
          <label>原启动请求 ID <input v-model="request" maxlength="128" autocomplete="off" required></label>
          <button class="secondary" type="submit" :disabled="busy">查询原启动</button>
          <button v-if="canFinish" class="secondary" type="button" :disabled="busy" @click="finish">推进收尾</button>
        </form>
        <p v-if="unknown" role="status" data-testid="run-operation-unknown">结果待确认，查询原启动请求可继续。</p>
        <p v-if="commandError" class="error" role="alert">{{ commandError }}</p>
      </details>
    </section>

    <p v-if="projection.projected==='STALE'" class="run-warning" role="status" data-testid="run-stale">
      观测已过期 · 下列为 {{ progress.observedAt }} 的快照。当前状态未知。
    </p>
    <p v-else-if="projection.projected==='UNKNOWN'" role="status" class="run-warning">运行状态未知 · {{ errorText(projection.error) }}</p>
    <template v-if="progress">
      <section class="run-panel">
        <div class="run-heading"><h2>执行进度</h2><strong>{{ phaseLabels[progress.run.phase] || progress.run.phase }}</strong></div>
        <p class="run-wait" data-testid="run-wait">{{ waitLabels[progress.calculation.waitingFor] || '等待状态未知' }}</p>
        <dl class="run-id-list">
          <div><dt>运行范围</dt><dd class="mono" data-testid="run-scope">{{ progress.run.runScope }}</dd></div>
          <div><dt>固定规则修订</dt><dd>{{ progress.run.graphRevision }}</dd></div>
          <div><dt>运行规范摘要</dt><dd class="mono">{{ progress.run.runSpecFingerprint || '待固定' }}</dd></div>
          <div><dt>分析区间</dt><dd v-if="progress.range">{{ timestamp(progress.range.startMillis) }} 至 {{ timestamp(progress.range.endMillis) }}</dd><dd v-else>{{ progress.input.continuous ? '持续输入' : '待登记' }}</dd></div>
        </dl>
        <dl class="run-meters">
          <div><dt>来源已接管</dt><dd>{{ displayValue(progress.input.admitted) }}</dd></div>
          <div><dt>来源已结算</dt><dd>{{ displayValue(progress.input.settled) }}</dd></div>
          <div><dt>已提交帧</dt><dd>{{ displayValue(progress.calculation.committedFrames) }}</dd></div>
          <div><dt>已确认帧（R）</dt><dd>{{ displayValue(progress.calculation.confirmedFrames) }}</dd></div>
          <div><dt>已捕获结果</dt><dd>{{ displayValue(progress.capture.capturedEffects) }}</dd></div>
        </dl>
        <div v-if="progress.input.continuous" class="run-source" aria-label="来源保管">
          <p data-testid="run-source-retention">来源保管占用
            <strong v-if="sourceRetention">{{ sourceRetention.retained }} / {{ sourceRetention.capacity }} 个位置</strong>
            <span v-else>未知</span>
          </p>
          <p data-testid="run-source-pressure" :class="sourceRetention?.backpressured ? 'run-warning' : 'muted'">
            {{ sourcePressureLabel(sourceRetention) }}
          </p>
        </div>
        <p>来源水位线 {{ timestamp(progress.input.watermarkMillis) }}</p>
        <ul v-if="progress.input.lanes.length" class="run-list" aria-label="来源分片">
          <li v-for="lane in progress.input.lanes" :key="lane.partition">{{ lane.partition }} ·
            {{ {ACTIVE:'活跃', IDLE:'空闲', ENDED:'已结束'}[lane.mode] || lane.mode }} · 已结算 {{ lane.settled }}/{{ lane.admitted }}
            · {{ timestamp(lane.watermarkMillis) }}</li>
        </ul>
        <p v-if="progress.input.discarded.length" data-testid="run-discards">已审计终结
          <span v-for="row in progress.input.discarded" :key="row.reason">{{ discardLabels[row.reason] || row.reason }} {{ row.count }} 条 </span>
        </p>
        <p v-if="!progress.calculation.detailComplete" class="muted" data-testid="run-detail-truncated">
          窗口明细超出读取预算。保管、待捕获与交付状态仍按各自的服务记录显示。
        </p>
        <details v-if="progress.calculation.units.length" open>
          <summary>执行单元与窗口（{{ progress.calculation.unitCount }}）</summary>
          <ul class="run-list">
            <li v-for="unit in progress.calculation.units" :key="unit.stageId + unit.unitId">
              <span class="mono run-unit">{{ unit.unitId }}</span> · 帧 {{ unit.confirmed }}/{{ unit.committed }} ·
              {{ unit.finalized ? '分析区间已结算' : unit.watermarkPending ? '水位线结算中' :
                progress.calculation.detailComplete ? '等待输入或时间进度' : '窗口状态未取得' }}
              <span v-if="unit.publishedMillis"> · 已发布水位线 {{ timestamp(unit.publishedMillis) }}</span>
              <span v-if="unit.pendingMillis"> · 待结算到 {{ timestamp(unit.pendingMillis) }}</span>
              <span v-if="unit.publicationMillis"> · 发布时间 {{ timestamp(unit.publicationMillis) }}</span>
              <ul v-if="unit.windows.length">
                <li v-for="(window,index) in unit.windows" :key="index">开放窗口 · {{ window.nodeId }} · 名义结束 {{ timestamp(window.dueMillis) }}</li>
              </ul>
              <p v-if="unit.windowsTruncated" class="muted">窗口列表仅显示已取得的部分。</p>
            </li>
          </ul>
        </details>
      </section>

      <section class="run-panel" aria-labelledby="run-results-title">
        <div class="run-heading"><h2 id="run-results-title">捕获结果</h2>
          <span v-if="projection.results">显示 {{ effective.length }} / {{ projection.results.totalEffects }}</span>
        </div>
        <p v-if="projection.results?.truncated" class="run-warning" data-testid="run-truncated">查询条数已达上限，列表仅显示部分结果。</p>
        <p data-testid="run-pending-capture">待捕获结果 <strong>{{ progress.capture.pendingEffects ?? '未知' }}</strong></p>
        <p v-if="progress.capture.quotaBlocked" class="run-warning" data-testid="run-quota">捕获额度已满。已提交 {{ progress.capture.committedEffects }} 项，已捕获 {{ progress.capture.capturedEffects }} 项。</p>
        <p v-if="projection.resultError" role="status">结果详情暂不可读 · {{ errorText(projection.resultError) }}</p>
        <p v-else-if="projection.results && !effective.length" class="muted">当前快照没有已捕获结果。</p>
        <div v-if="effective.length" class="run-table-scroll" tabindex="0" aria-label="捕获结果表格，可横向滚动">
          <table class="run-table">
            <thead><tr><th scope="col">对象</th><th scope="col">时间</th><th scope="col">结果</th>
              <th scope="col">完整性</th><th scope="col">凭证</th></tr></thead>
            <tbody>
              <tr v-for="{effect,value} in effective" :key="effect.effectId" data-testid="run-result" :data-effect-id="effect.effectId">
                <td>{{ value.entity }}</td>
                <td>
                  <template v-if="value.start || value.end">{{ value.start || '未知' }}
                    <template v-if="value.end"><br>至 {{ value.end }}</template>
                  </template>
                  <template v-else>{{ value.publication || '未知' }}</template>
                  <small v-if="value.nominalEnd">名义结束 {{ value.nominalEnd }}</small>
                  <small v-if="value.coverage">已覆盖至 {{ value.coverage }}</small>
                </td>
                <td>
                  <strong>{{ value.title }}</strong>
                  <dl v-if="value.details.length" class="run-result-fields">
                    <div v-for="[label, amount] in value.details" :key="label">
                      <dt>{{ label }}</dt><dd>{{ amount }}</dd>
                    </div>
                  </dl>
                </td>
                <td>{{ value.quality }}</td>
                <td><button type="button" class="text-button" :aria-pressed="selectedEffect?.id===effect.effectId" @click="inspect(effect)">查看效果</button></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="selectedEffect" class="run-effect" aria-live="polite">
          <strong>效果身份</strong> <span class="mono">{{ selectedEffect.id }}</span>
          <p v-if="selectedEffect.loading">正在查询交付凭证…</p>
          <p v-else-if="selectedEffect.error">{{ selectedEffect.error }}</p>
          <dl v-else-if="selectedEffect.detail" class="run-id-list">
            <div><dt>交付状态</dt><dd>{{ targetLabels[selectedEffect.detail.state] || '未知' }}</dd></div>
            <div><dt>原帧摘要</dt><dd class="mono">{{ selectedEffect.detail.frameDigest }}</dd></div>
            <div><dt>目标凭证</dt><dd class="mono">{{ selectedEffect.detail.receiptId || '未取得' }}</dd></div>
          </dl>
        </div>
      </section>

      <section class="run-panel">
        <h2>交付与资源释放</h2>
        <p v-if="projection.deliveryState==='BOUND'" class="muted">捕获完成后才能进入目标交付，目标确认单独记录。</p>
        <p data-testid="run-delivery" v-if="projection.deliveryState==='BOUND'">目标 {{ projection.delivery.targetId }} ·
          待派发 {{ projection.delivery.pending }} · 确认未知 {{ projection.delivery.unknown }}
          · 目标已观察 {{ projection.delivery.observed }} · 已确认 {{ projection.delivery.acknowledged }}</p>
        <p data-testid="run-delivery" v-else class="muted" role="status">{{ {
          LOADING:'正在查询外部交付状态…', ERROR:'外部交付状态暂不可查。',
          UNBOUND:'当前使用平台捕获。', WAITING:'等待取得交付状态。'
        }[projection.deliveryState] }}</p>
        <p data-testid="run-release">{{ progress.release.confirmed ? '已取得释放证明' : '释放尚未确认' }}
          · Worker {{ progress.release.worker || '未登记' }} · 运行门 {{ progress.release.gate || '未登记' }}
          · 已关闭引用 {{ progress.release.closedReferences }}/{{ progress.release.references }}</p>
      </section>
    </template>
    </template>
  </main>
</template>

<style scoped>
.run-workspace { max-width:1400px; margin:0 auto; padding:20px; display:grid; gap:14px; }
.run-panel { min-width:0; background:var(--surface); border:1px solid var(--line); border-radius:8px; padding:16px 20px; }
.run-panel h1 { font-size:1.35rem; margin:0 0 12px; }
.run-panel h2 { font-size:1.08rem; margin:0 0 8px; }
.run-form,.run-heading { display:flex; flex-wrap:wrap; align-items:end; gap:12px; }
.run-heading { align-items:center; justify-content:space-between; }
.run-form { margin:6px 0 12px; }
.run-form label { display:grid; gap:5px; min-width:0; }
.run-form input,.run-form select { max-width:100%; min-height:40px; border:1px solid var(--line); border-radius:5px; padding:6px 10px; background:var(--surface); color:inherit; }
.run-form input { width:min(22rem,75vw); }
.run-workspace :where(summary,button,input,select,[tabindex]):focus-visible { outline:2px solid var(--cyan); outline-offset:2px; }
.run-wait { color:var(--cyan); font-weight:700; }
.run-warning { border-inline-start:3px solid var(--amber); background:var(--warning); color:var(--amber); padding:10px; }
.run-id-list,.run-meters { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,12rem),1fr)); gap:12px; }
.run-id-list dt,.run-meters dt { font-size:.85rem; color:var(--muted); }
.run-id-list dd,.run-meters dd { margin:3px 0 0; overflow-wrap:anywhere; }
.run-meters { padding:10px 0; border-block:1px solid var(--line); font-variant-numeric:tabular-nums; }
.run-meters dd { font-size:1.25rem; font-weight:700; }
.run-source { margin:12px 0; }
.run-source p { margin:4px 0; }
.run-list { margin:8px 0; padding-inline-start:22px; }
.run-list li { margin:.3rem 0; overflow-wrap:anywhere; }
.run-unit { font-size:.82rem; }
.run-table-scroll { overflow:auto; }
.run-table { width:100%; border-collapse:collapse; text-align:left; font-variant-numeric:tabular-nums; }
.run-table th,.run-table td { padding:10px 8px; border-bottom:1px solid var(--line); vertical-align:top; }
.run-table th { white-space:nowrap; background:var(--raised); }
.run-table td:nth-child(2) { min-width:13rem; }
.run-table td small { display:block; }
.run-result-fields { display:grid; grid-template-columns:repeat(auto-fit,minmax(8rem,1fr)); gap:6px 12px;
  margin:6px 0 0; min-width:12rem; }
.run-result-fields dt { color:var(--muted); font-size:.85rem; }
.run-result-fields dd { margin:1px 0 0; overflow-wrap:anywhere; }
.run-effect { margin:12px 0 0; overflow-wrap:anywhere; }
@media (max-width:640px) { .run-workspace { padding:10px; } .run-panel { padding:12px; } }
</style>
