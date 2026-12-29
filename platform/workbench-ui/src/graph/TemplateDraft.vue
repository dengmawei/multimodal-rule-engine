<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {LatestRead} from '../catalog/latest-read.js';
import {createCommand} from '../shared/command.js';
import StateLabel from '../shared/StateLabel.vue';
import {useWorkspace} from '../shell/workspace.js';
import {readReview,templateDraftRequest,writeTemplateDraft,publishNewTemplate} from './template-authoring.js';

const props = defineProps({draft:Object, fingerprint:String, active:Boolean, ready:Boolean});
const {client,space,signal} = useWorkspace();
const dialog = ref(null), name = ref(''), error = ref('');
const review = shallowRef(null), command = shallowRef(null);
const receipt = shallowRef(null), confirming = ref(false);
const latest = new LatestRead();
const target = computed(() => props.active && props.ready && props.fingerprint && props.draft ? {
  spaceId:space, graphId:props.draft.graphId, graphRevision:props.draft.revision, planFingerprint:props.fingerprint
} : null);
const canPublish = computed(() => command.value?.state.phase === 'CONFIRMED' && receipt.value &&
  target.value && ['spaceId','graphId','graphRevision','planFingerprint'].every(k => target.value[k] === receipt.value[k]));

function clearReview() {
  confirming.value = false;
  latest.invalidate();
  review.value = null;
  error.value = '';
  name.value = '';
}
// 切页或编辑立即丢弃审阅，已发出的写入仍按原身份查证。
watch(target, () => { clearReview(); dialog.value?.close(); });
onBeforeUnmount(() => { latest.invalidate(); command.value?.dispose(); });

function open() {
  dialog.value.showModal();
  if (command.value || !target.value) return;
  clearReview();
  void latest.run(() => readReview(client,target.value), result => {
    if (result.blocker) error.value = result.blocker;
    else review.value = result.review;
  }, failure => {
    error.value = failure.status === 404 ? '未找到另存审阅接口或指定修订，请核对服务版本。'
      : failure.code === 'TEMPLATE_TRIAL_REQUIRED' ? '请对当前修订执行整图隔离试算，至少生成一次符合预期的完整拟输出。'
      : failure.code === 'TEMPLATE_REBUILD_UNSUPPORTED' ? '此规则无法按当前模板声明重建。'
      : failure.status === 403 ? '当前账户无权审阅此规则。' : '无法核对当前修订的试算与脱敏声明，请重试。';
  });
}

function submit() {
  if (command.value || !review.value || !target.value || !name.value.trim()) return;
  const input = templateDraftRequest(crypto.randomUUID(),name.value,target.value,review.value);
  async function run(checking) {
    try {
      const result = await writeTemplateDraft(client,space,input,checking);
      receipt.value = {...result,name:input.name};
      return {requestId:input.requestId,phase:'CONFIRMED',
        message:'已生成模板草稿 ' + result.templateId + ' · R' + result.revision + '，尚未发布。'};
    } catch (e) {
      if (!checking && [403,409,422].includes(e.status) &&
          ['FORBIDDEN','TEMPLATE_WRITE_FORBIDDEN','GRAPH_REVISION_CONFLICT','TEMPLATE_REVIEW_STALE',
            'TEMPLATE_TRIAL_REQUIRED','TEMPLATE_REBUILD_UNSUPPORTED'].includes(e.code)) {
        return {requestId:input.requestId,phase:'REJECTED',message:'权限或审阅依据已变化，请重新核对。'};
      }
      throw e;
    }
  }
  clearReview();
  command.value = createCommand({requestId:input.requestId,signal,timeoutMs:0,
    submit:() => run(false),verify:() => run(true)});
  command.value.submit();
}
// 发布有独立请求身份。只对已核实的草稿首次发布，超时或回执不符时仅查原请求。
function publish() {
  if (!confirming.value || !canPublish.value) return;
  const source = receipt.value;
  const requestId = crypto.randomUUID();
  async function run(checking) {
    try {
      const result = await publishNewTemplate(client,space,source,requestId,checking);
      return {requestId,phase:'CONFIRMED',
        message:'已发布新模板「'+source.name+'」 · '+result.templateId+' · R1。请在场景模板中重新选择机组和目标。'};
    } catch (e) {
      if (!checking && [403,409,422].includes(e.status) &&
          ['FORBIDDEN','GRAPH_WRITE_FORBIDDEN','TEMPLATE_REVISION_CONFLICT','TEMPLATE_REBUILD_UNSUPPORTED'].includes(e.code)) {
        return {requestId,phase:'REJECTED',message:'发布被拒绝，请核对模板草稿状态和发布权限。'};
      }
      throw e;
    }
  }
  command.value.dispose();
  receipt.value = null;
  confirming.value = false;
  command.value = createCommand({requestId,signal,timeoutMs:0,
    submit:() => run(false),verify:() => run(true)});
  command.value.submit();
}
function closeReceipt() {
  command.value.dispose();
  receipt.value = null;
  command.value = null;
  dialog.value.close();
}
</script>

<template>
  <button class="secondary" :disabled="!target && !command" @click="open"
    :title="target || command ? '' : '请先保存并通过规则校验，再核对隔离试算报告'">
    {{command?'查看模板另存回执':'另存为模板草稿'}}
  </button>
  <Teleport to="body">
    <dialog ref="dialog" aria-labelledby="template-title" @close="clearReview">
      <header class="section-heading">
        <h2 id="template-title">另存为模板草稿</h2>
        <button class="text-button" @click="dialog.close()">关闭</button>
      </header>
      <section v-if="command" role="status">
        <StateLabel :state="command.state.phase"/>　{{command.state.message}}
        <p>原请求 ID　<code>{{command.state.requestId}}</code></p>
        <button v-if="command.state.phase==='UNCONFIRMED'" class="secondary" @click="command.verify()">查证原请求</button>
        <template v-if="canPublish">
          <div v-if="confirming">
            <p>将「{{receipt.name}}」作为新模板 R1 发布到当前空间目录。其他有权用户可据此建图，原规则和运行状态保持不变。</p>
            <button class="primary" @click="publish">确认发布新模板</button>
            <button class="secondary" @click="confirming=false">取消发布</button>
          </div>
          <button v-else class="primary" @click="confirming=true">发布为新模板</button>
        </template>
        <button v-if="['REJECTED','CONFIRMED'].includes(command.state.phase)" class="secondary" @click="closeReceipt">关闭回执</button>
      </section>
      <p v-else-if="error" class="notice" role="alert">{{error}}</p>
      <form v-else-if="review" @submit.prevent="submit">
        <p>{{draft.title}} · {{review.graphId}} · 修订 {{review.graphRevision}}</p>
        <p class="notice">校验通过 · 整图隔离试算通过 · 覆盖完整<br>报告 {{review.trial.reportId}}</p>
        <h3>保留算子图、精确包和以下声明</h3>
        <dl>
          <template v-for="[label,rows] in [['输入角色',review.inputs],['开放参数',review.parameters],['输出声明',review.outputs]]" :key="label">
            <dt>{{label}}</dt>
            <dd><div v-for="row in rows" :key="row.id">{{row.label}} · {{row.id}} · {{row.type}}
              <small>{{row.requirement || row.description || ('默认 '+row.defaultValue+' · '+row.constraint)}}</small>
            </div><span v-if="!rows.length">无</span></dd>
          </template>
        </dl>
        <h3>移除现场信息</h3>
        <p>设备与资产实例、绑定和快照、写权、目标地址与凭据、现场样本及运行身份均不保留。</p>
        <label>模板名称<input v-model="name" maxlength="256" required></label>
        <button class="primary" :disabled="!name.trim()">确认另存模板草稿</button>
        <small>只创建草稿，发布需单独确认。</small>
      </form>
      <p v-else role="status">正在核对修订、试算报告与模板声明…</p>
    </dialog>
  </Teleport>
</template>

<style scoped>
dialog{width:min(620px,94vw);padding:22px;color:var(--ink);background:var(--surface);border:1px solid var(--line);border-radius:10px;overflow-wrap:anywhere}
dialog::backdrop{background:#071a3459}
h2{margin:0;font-size:20px}
h3{margin:18px 0 8px;font-size:15px}
dl{display:grid;grid-template-columns:auto 1fr;gap:12px;padding:12px;background:var(--raised)}
dd{margin:0}
dt,small{color:var(--muted)}
small,input{display:block}
input{width:100%;margin:6px 0 14px}
</style>
