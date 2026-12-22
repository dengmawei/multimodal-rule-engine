<script setup>
import {computed, ref, shallowRef, watch} from 'vue';
import {AcquisitionApi} from '../api/acquisition-api.js';
import {useIntake} from '../acquisition/intake.js';
import StreamForm from '../acquisition/StreamForm.vue';
import SamplePreview from '../acquisition/SamplePreview.vue';
import RegistrationForm from '../acquisition/RegistrationForm.vue';
import PointDirectory from '../acquisition/PointDirectory.vue';
import CatalogSync from '../acquisition/CatalogSync.vue';
import PressureTrial from '../acquisition/PressureTrial.vue';
import SourceStatus from '../acquisition/SourceStatus.vue';
import {pressureStream} from '../acquisition/pressure.js';

const props = defineProps({session: Object, route: Object});
const emit = defineEmits(['navigate','locate']);
const api = new AcquisitionApi(props.session.client, props.session.space);
const {topics, topic, origin, observed, settings, samples, lastSample, devices, busy, locked, validStream, error, notice,
  conflicts, unresolved, readOnly, refresh, loadStream, preview, register, verify, clearMessages, sync, toggleSync} =
  useIntake(api, props.session.signal);
const {active:syncing, local, plan, progress, lastVersion} = sync;
const position = shallowRef(null);
const lookup = ref(null), historyKey = ref(null), querying = ref(false), queryError = ref('');
const sampling = computed(() => props.route.view === 'ingress' && !props.route.source);
const directory = computed(() => props.route.source && ['ingress','assets'].includes(props.route.view));
const trialOpen = ref(false);

function applyPressure(mode) {
  if (busy.value || locked.value || !origin.value) return;
  settings.value.stream = pressureStream(mode, api.space, origin.value.sourceInstanceId);
  trialOpen.value = false;
}

watch(sampling, active => {
  if (active && !origin.value && !busy.value) void refresh();
}, {immediate:true});

function openDirectory(stream = validStream.value) {
  if (!stream) return;
  position.value = null;
  emit('navigate', 'ingress', {
    source: stream.sourceInstanceId, stream: stream.streamId,
    streamRevision: stream.streamRevision, parserRevision: stream.parserRevision
  });
}

function findStream() {
  const current = validStream.value;
  historyKey.value = {spaceId: api.space, streamId: current?.streamId ?? '',
    streamRevision: current?.streamRevision ?? '', parserRevision: current?.parserRevision ?? ''};
  queryError.value = '';
  lookup.value.showModal();
}

async function findDirectory() {
  if (querying.value) return;
  const request = historyKey.value;
  querying.value = true;
  queryError.value = '';
  try {
    const page = await api.catalog(request);
    if (historyKey.value !== request || !lookup.value?.open) return;
    lookup.value.close();
    openDirectory(page.ref);
  } catch (cause) {
    queryError.value = cause.code === 'STREAM_NOT_FOUND' ? '该修订尚未登记。' :
      '无法读取目录，请核对流 ID、修订号和空间权限。';
  } finally {
    querying.value = false;
  }
}
</script>

<template>
  <main v-if="sampling || directory" class="acquisition">
    <div class="section-heading">
      <h1>{{ route.view === 'assets' ? '业务资产' : '数据接入' }}</h1>
      <div v-if="sampling && syncing" class="actions">
        <button :disabled="!!busy || locked" @click="toggleSync">返回采样</button>
        <button :disabled="!!busy || locked" @click="openDirectory()">查看采集目录</button>
      </div>
      <div v-else-if="sampling" class="actions">
        <button :aria-expanded="trialOpen" @click="trialOpen=!trialOpen">JSON 试解析</button>
        <button :disabled="!validStream || !!busy || locked" @click="toggleSync">目录同步</button>
        <button class="text-button" @click="findStream">查历史修订</button>
        <button :disabled="!validStream || !!busy" @click="openDirectory()">查看采集目录</button>
      </div>
    </div>
    <PointDirectory v-if="directory" :api="api" :route="route" :position="position"
      @remember="position=$event" @navigate="(view,target) => emit('navigate',view,target)" @locate="emit('locate',$event)"/>
    <template v-else>
      <dialog ref="lookup" aria-label="按修订查询目录">
        <form v-if="historyKey" @submit.prevent="findDirectory">
          <h2>按修订查询目录</h2>
          <p class="muted">从采集目录核对已登记的来源，无需连接原主题。</p>
          <fieldset :disabled="querying">
            <label>流 ID<input v-model="historyKey.streamId" required maxlength="128"></label>
            <label>流修订<input v-model="historyKey.streamRevision" required inputmode="numeric" maxlength="128"></label>
            <label>解析修订<input v-model="historyKey.parserRevision" required inputmode="numeric" maxlength="128"></label>
          </fieldset>
          <p v-if="queryError" class="error" role="alert">{{ queryError }}</p>
          <div class="actions">
            <button type="button" @click="lookup.close()">取消</button>
            <button type="submit" class="primary" :disabled="querying">查询目录</button>
          </div>
        </form>
      </dialog>
      <CatalogSync v-if="syncing" :stream="settings.stream" :local="local" :plan="plan" :progress="progress"
        :last-version="lastVersion" :busy="busy" :locked="locked" :read-only="readOnly"
        @load="sync.load" @submit="register" @edit="clearMessages">
        <p v-if="error && !plan" role="alert" class="error">{{ error }}</p>
      </CatalogSync>
      <PressureTrial v-show="trialOpen && !syncing" :can-apply="!!origin && !busy && !locked" @apply="applyPressure"/>
      <section v-if="!syncing" class="intake-panel" aria-label="Kafka 来源">
        <fieldset :disabled="locked">
          <div class="section-heading">
            <h2>Kafka 来源</h2>
            <button class="text-button" @click="refresh()">刷新来源</button>
          </div>
          <SourceStatus :observed="observed" :connected="!!origin" :loading="busy==='source'"/>
          <div class="source-picker">
            <label class="control">授权连接
              <select aria-label="授权连接" :disabled="!topics.length">
                <option>{{ topics.length ? '当前空间 Kafka' : busy==='source' ? '正在读取…' : error ? '连接状态未知' : '暂无可用连接' }}</option>
              </select>
            </label>
            <label class="control">主题
              <select aria-label="主题" v-model="topic" :disabled="!topics.length" @change="refresh(topic)">
                <option v-for="name in topics" :key="name">{{ name }}</option>
              </select>
            </label>
            <div v-if="origin" class="source-identity">
              <span>来源实例</span>
              <code>{{ origin.sourceInstanceId }}</code>
            </div>
          </div>
          <p v-if="busy==='source'" role="status" class="muted">正在获取授权主题与实例…</p>
          <template v-if="origin">
            <div class="source-details">
              <span>集群 <code>{{ origin.clusterId }}</code></span>
              <span>主题实例 <code>{{ origin.topicId }}</code></span>
              <button v-if="!settings.stream.layout" class="text-button" :disabled="!!busy || !validStream" @click="loadStream">读取已登记声明</button>
            </div>
            <StreamForm :origin="origin" :settings="settings" :busy="busy==='preview'" @sample="preview"/>
          </template>
        </fieldset>
      </section>
      <SamplePreview v-if="samples.length" :samples="samples"/>
      <section v-if="lastSample && samples.some(row => row.error)" class="intake-panel" aria-label="上次成功采样">
        <h2>上次成功采样</h2>
        <p class="muted">{{ lastSample.deviceId }} · 分区 {{ lastSample.partition }} · 位置 {{ lastSample.position }} · {{ lastSample.timestamp }} ms · 仅供核对</p>
        <div class="actions">
          <span v-for="field in lastSample.values" :key="field.pointCode">{{ field.pointCode }} <b>{{ field.literal }} {{ field.unit }}</b></span>
        </div>
      </section>
      <RegistrationForm v-if="!syncing && devices.length" :devices="devices" :busy="busy==='write'" :read-only="readOnly"
        :frozen="!!unresolved || busy==='check'"
        @edit="clearMessages" @submit="register"/>
      <div v-if="error && (!syncing || plan)" class="error" role="alert">
        {{ error }}
        <div v-for="item of conflicts" :key="item">{{ item }}</div>
      </div>
      <div v-if="notice" class="notice" role="status">
        {{ notice }}
        <div v-if="unresolved" class="actions">
          <button :disabled="!!busy" @click="verify()">查证原批次</button>
          <button :disabled="!!busy || readOnly" @click="register([])">重试原批次</button>
        </div>
        <button v-else-if="devices.length" class="text-button" @click="openDirectory()">打开采集目录</button>
      </div>
    </template>
  </main>
</template>

<style scoped>
.acquisition{max-width:1440px;margin:0 auto;padding:var(--gap);min-width:0;overflow-wrap:anywhere}
h1{margin:0}
dialog{width:min(410px,92vw);padding:20px;border:1px solid var(--line);border-radius:8px;background:var(--surface);color:var(--ink)}
dialog::backdrop{background:#020c18aa}
dialog label{display:grid;gap:4px;margin-bottom:14px}
dialog .actions{justify-content:end}
.acquisition :deep(.intake-panel){background:var(--surface);border:1px solid var(--line);border-radius:8px;padding:var(--gap);margin-bottom:var(--gap);min-width:0}
.acquisition :deep(.intake-panel label:not(.actions,.field-check)){display:grid;gap:5px;min-width:0;color:var(--muted);font-size:13px}
.acquisition :deep(.intake-panel input:not([type=checkbox])),.acquisition :deep(select){width:100%;min-width:0;color:var(--ink);font-size:14px}
.acquisition :deep(.actions select){width:auto}
.source-picker{display:grid;grid-template-columns:1fr 1.4fr 2fr;gap:12px;align-items:end}
.source-identity{display:grid;gap:5px;min-width:0;color:var(--muted);font-size:13px}
.source-identity code{color:var(--cyan);min-height:39px;display:flex;align-items:center;overflow-wrap:anywhere}
.source-details{display:flex;margin:var(--row) 0;gap:4px 20px;align-items:center;flex-wrap:wrap;color:var(--muted);font-size:13px;
  border-bottom:1px solid var(--line);padding-bottom:var(--row)}
.source-details button{margin-left:auto}
@media(max-width:850px){
  .source-picker{grid-template-columns:repeat(2,minmax(0,1fr))}
  .source-identity{grid-column:1/-1}
  .source-identity code{min-height:0}
}
@media(max-width:540px){
  .acquisition{padding:12px}
  .acquisition :deep(.intake-panel){padding:14px}
  .source-picker{grid-template-columns:minmax(0,1fr)}
  .source-details button{margin-left:0}
  .acquisition :deep(.actions select){width:100%}
}
</style>
