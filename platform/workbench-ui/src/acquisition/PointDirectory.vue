<script setup>
import {computed, nextTick, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import ObjectList from '../shared/ObjectList.vue';
import AssetPanel from '../assets/AssetPanel.vue';
import {fieldName} from './stream.js';
import {locateRows, pointTarget, targetStream} from './directory.js';

const props = defineProps({api: Object, route: Object, position: Object});
const emit = defineEmits(['navigate', 'locate', 'remember']);
const showingTarget = computed(() => props.route.view === 'assets');
const rows = shallowRef([]), cursor = ref(null), pending = ref(false), error = ref('');
const selected = computed(() => rows.value.find(row => row.acquisitionPointId === props.route.point));
const scope = computed(() => JSON.stringify(targetStream(props.api.space, props.route)));
const items = computed(() => rows.value.map(row => ({
  id: row.acquisitionPointId, revision: props.route.streamRevision,
  label: row.deviceId, detail: [row.fieldPath, row.pointCode, fieldName(row.fieldPath)].join(' '), data: row
})));
let read = 0;

async function load(more = false) {
  const ticket = ++read;
  const target = props.route;
  error.value = '';
  pending.value = true;
  if (!more) {
    rows.value = [];
    cursor.value = null;
  }

  try {
    const ref = targetStream(props.api.space, target);
    const page = more ? await props.api.catalog(ref, cursor.value) :
      await locateRows(props.api, ref, list => !target.point || list.some(row => row.acquisitionPointId === target.point),
        () => ticket === read);
    if (ticket !== read) return;
    rows.value = [...rows.value, ...page.rows];
    cursor.value = page.nextAfter;
    if (target.point && !selected.value) error.value = '原采集点已失效，请重新选择。';
  } catch (cause) {
    if (ticket !== read) return;
    rows.value = [];
    cursor.value = null;
    error.value = [401,403].includes(cause.status) ? '无权读取采集目录。' :
      cause.code === 'STREAM_NOT_FOUND' ? '此修订尚未登记。' : '无法核对原来源和修订，当前状态未知。请重新查询。';
  } finally {
    if (ticket === read) pending.value = false;
  }

  if (!more && !showingTarget.value && props.position?.scope === scope.value && selected.value) {
    await nextTick();
    if (ticket === read) window.scrollTo(0, props.position.pageY);
  }
}

watch([showingTarget, scope, () => showingTarget.value ? props.route.point : null], () => load(), {immediate:true});
onBeforeUnmount(() => { read++; });

function select(item, position) {
  emit('remember', {...position, pageY: window.scrollY});
  emit('locate', pointTarget(targetStream(props.api.space, props.route), item.data));
}

function cancel() {
  if (props.position?.scope === scope.value && props.position.selected?.id === props.route.point &&
      props.position.depth === history.state?.depth) history.back();
  else emit('navigate', 'ingress', props.route);
}

function bind() {
  if (!selected.value || pending.value) return;
  emit('remember', {...props.position, pageY: window.scrollY, depth: history.state?.depth + 1});
  emit('navigate', 'assets', pointTarget(targetStream(props.api.space, props.route), selected.value));
}
</script>

<template>
  <section class="intake-panel" aria-label="采集目录">
    <div class="section-heading">
      <h2>{{ showingTarget ? '测点绑定' : '采集目录' }}</h2>
      <button v-if="showingTarget" class="secondary" @click="cancel">取消并返回目录</button>
      <div v-else class="actions">
        <button class="text-button" :disabled="pending" @click="load()">刷新目录</button>
        <button @click="emit('navigate','ingress',{})">返回采样</button>
      </div>
    </div>
    <div class="stream-info">
      <strong>{{ route.stream }}</strong>
      <span>流修订 {{ route.streamRevision }}</span>
      <span>解析修订 {{ route.parserRevision }}</span>
      <span>来源实例 <code>{{ route.source }}</code></span>
    </div>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <p v-if="pending" role="status">正在核对采集目录…</p>
    <template v-if="showingTarget">
      <div v-if="selected" class="target">
        <h3>待绑定采集点 <code>{{ selected.acquisitionPointId }}</code></h3>
        <p>{{ selected.deviceId }} · {{ fieldName(selected.fieldPath) }} · {{ selected.fieldPath }}</p>
        <p>点码 {{ selected.pointCode }} · {{ selected.type }} · {{ selected.unit }}</p>
        <AssetPanel class="embedded" :preset="selected" :source="targetStream(api.space,route)"/>
        <div class="actions">
          <button @click="cancel">返回采集目录</button>
          <button class="text-button" @click="emit('navigate','assets',{})">打开资产目录</button>
        </div>
      </div>
    </template>
    <template v-else-if="!pending || rows.length">
      <ObjectList v-if="rows.length" label="筛选采集点" placeholder="按设备、采集点 ID 或字段路径筛选"
        :scope="scope" :items="items" :restore="position" remember="ingress" :disabled="pending"
        :selected="selected ? {id:route.point,revision:route.streamRevision} : null" @select="select">
        <template #tools><span class="muted">{{ rows.length }} 个点{{ cursor ? '（已加载）' : '' }}</span></template>
        <template #default="{item}">
          <span><strong>{{ item.label }} · {{ fieldName(item.data.fieldPath) }}</strong><small>{{ item.data.fieldPath }}</small></span>
          <code>{{ item.id }}</code><small>{{ item.data.type }} · {{ item.data.unit }}</small>
        </template>
      </ObjectList>
      <p v-else-if="!error" class="muted">该流修订暂无采集点。</p>
      <button v-if="cursor" :disabled="pending" @click="load(true)">加载更多设备</button>
      <div v-if="selected" class="section-heading binding">
        <span>已选 {{ selected.deviceId }} · {{ selected.fieldPath }} · <code>{{ selected.acquisitionPointId }}</code></span>
        <button class="primary" :disabled="pending" @click="bind">进入绑定</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.stream-info{margin:0 0 16px;display:flex;flex-wrap:wrap;gap:6px 20px;color:var(--muted)}
.stream-info strong{color:var(--ink)}
.binding,.target{margin:14px 0 0;border-top:1px solid var(--line);padding-top:16px}
.binding code,.target code{color:var(--cyan);font-weight:700}
@media(max-width:660px){
  :deep(.object-results){max-height:clamp(155px,calc(100dvh - 535px),360px)}
  .binding button{min-height:44px}
}
</style>
