<script setup>
import {computed, onMounted, reactive, ref, watch} from 'vue';
import {identity, revision} from '../preview/wire-values.js';

const props = defineProps({client: Object, space: String});
const base = '/api/control/spaces/' + identity(props.space) + '/acquisition/';
const call = (path, body = null) => props.client.call(base + path, body ? 'POST' : 'GET', body,
  undefined, {timeoutMillis:30000});
const topics = ref([]), topic = ref(''), origin = ref(null);
const busy = ref(false), message = ref(''), error = ref('');
const streamKey = reactive({streamId:'pump-temperature', streamRevision:'1', parserRevision:'3'});
const field = code => ({fieldPath:'properties.' + code, pointCode:code, type:{kind:'primitive', data:'FLOAT64'}, unit:'℃'});
const fields = ref([field('de'), field('nde')]);
const partition = ref(0), position = ref('0'), limit = ref(2);
const preview = ref(null), points = ref([]), page = ref(null);
const devices = computed(() => Array.from(new Set(points.value.map(p => p.deviceId))));
const reset = () => { preview.value = null; points.value = []; message.value = ''; error.value = ''; };
watch([fields, streamKey, partition, position, limit], reset, {deep:true, flush:'sync'});
watch(streamKey, () => { page.value = null; }, {flush:'sync'});

const reasons = {
  FORBIDDEN:'当前账号没有此空间的操作权限。',
  SOURCE_INSTANCE_CHANGED:'主题实例已更换，请重新获取来源并使用新修订。',
  STREAM_REVISION_CONFLICT:'此修订已冻结其他声明，请核对来源和字段或更换修订。',
  ACQUISITION_POINT_CONFLICT:'点号已被占用或设备字段已有其他点号。整批未写入，请核对目录。',
  RESULT_UNKNOWN:'结果待确认，请查询原修订的目录。若需重试，请保持本批内容不变。',
  STREAM_NOT_FOUND:'此流和解析修订尚未登记。', INVALID_REQUEST:'请检查字段、修订号与采样范围。',
  BRIDGE_IDENTITY_INVALID:'请检查流 ID、点码和采集点 ID。', BRIDGE_REVISION_INVALID:'修订与位置须为非负整数。',
  SOURCE_UNAVAILABLE:'无法读取来源，请检查 Kafka 连接和主题。'
};
async function run(action) {
  if (busy.value) return;
  busy.value = true;
  message.value = error.value = '';
  try { await action(); }
  catch (cause) {
    const code = cause.code ?? cause.message;
    if (code === 'SOURCE_INSTANCE_CHANGED') { reset(); origin.value = null; }
    if (cause.status === 401 || cause.status === 403) { reset(); page.value = null; }
    error.value = reasons[code] ?? ('操作未完成，错误码 ' + code);
  } finally { busy.value = false; }
}

async function source() {
  reset();
  page.value = origin.value = null;
  topics.value = (await call('topics')).topics;
  if (!topics.value.includes(topic.value)) topic.value = topics.value[0];
  origin.value = await call('source?' + new URLSearchParams({topic:topic.value}));
  partition.value = origin.value.partitions[0];
}
onMounted(() => run(source));

function key() {
  identity(streamKey.streamId);
  revision(streamKey.streamRevision);
  revision(streamKey.parserRevision);
  return {...streamKey};
}

async function sample() {
  reset();
  revision(position.value);
  const stream = {formatVersion:1, ref:{...key(), spaceId:props.space, sourceInstanceId:origin.value.sourceInstanceId},
    fields:fields.value};
  const data = await call('preview', {topic:topic.value, stream, partition:partition.value,
    position:position.value, limit:limit.value});
  preview.value = data;
  if (!data.samples.length) { message.value = '此位置暂无可见报文。'; return; }
  if (data.samples.some(row => row.pointer)) { error.value = '样本含解析错误，请核对字段或调整采样范围。'; return; }

  // 一台设备可能反复上报。同一路径只登记一次，位置及每次读数仍可逐条核对。
  const seen = new Set();
  for (const row of data.samples) for (const reading of row.readings) {
    const {deviceId, field, value} = reading;
    const id = deviceId + '/' + field.fieldPath;
    if (seen.has(id)) continue;
    seen.add(id);
    const prior = page.value?.stream.ref.sourceInstanceId === stream.ref.sourceInstanceId
      && page.value.points.find(p => p.deviceId === deviceId && p.fieldPath === field.fieldPath);
    points.value.push({deviceId, fieldPath:field.fieldPath, value:value.data.value, unit:field.unit,
      acquisitionPointId:prior?.acquisitionPointId ?? ''});
  }
}

async function directory(more = false) {
  const query = new URLSearchParams(key());
  if (more) query.set('after', page.value.nextAfter);
  else page.value = null;
  const next = await call('catalog?' + query);
  if (more) next.points = [...page.value.points, ...next.points];
  page.value = next;
}

async function register() {
  const batch = devices.value.map(deviceId => ({deviceId,
    points:points.value.filter(p => p.deviceId === deviceId).map(p => ({
      fieldPath:p.fieldPath, acquisitionPointId:identity(p.acquisitionPointId)
    }))}));
  await call('registrations', {topic:topic.value, stream:preview.value.stream, devices:batch});
  message.value = '登记已确认，正在回读目录。';
  await directory();
  message.value = '登记已确认，重复登记不增加采集点。';
}
</script>

<template>
  <main class="acq" :aria-busy="busy">
    <fieldset :disabled="busy">
      <div class="section-heading"><h2>Kafka 来源</h2>
        <button class="text-button" @click="run(source)">刷新来源</button></div>
      <label>授权主题<select v-model="topic" @change="run(source)">
        <option v-for="name in topics" :key="name">{{ name }}</option>
      </select></label>
      <p v-if="origin" class="muted mono">{{ origin.sourceInstanceId }}</p>
      <label>流 ID<input v-model="streamKey.streamId"></label>
      <div class="line">
        <label>流修订<input v-model="streamKey.streamRevision" inputmode="numeric"></label>
        <label>解析修订<input v-model="streamKey.parserRevision" inputmode="numeric"></label>
      </div>
      <div class="line">
        <label>分区<select v-model="partition"><option v-for="n in origin?.partitions" :key="n" :value="n">{{ n }}</option></select></label>
        <label>起始位置<input v-model="position" inputmode="numeric"></label>
        <label>条数<input v-model.number="limit" type="number" min="1" max="32"></label>
      </div>
      <details><summary>JSON 字段配置（{{ fields.length }}）</summary>
        <div v-for="(item,i) in fields" :key="i" class="definition">
          <label>字段路径<input v-model="item.fieldPath"></label>
          <div class="line"><label>点码<input v-model="item.pointCode"></label>
            <label>类型<select v-model="item.type.data"><option v-for="t in ['FLOAT64','INT32','INT64','STRING','BOOLEAN']" :key="t">{{ t }}</option></select></label>
            <label>单位<input v-model="item.unit"></label></div>
          <button class="text-button" :disabled="fields.length===1" @click="fields.splice(i,1)">移除此字段</button>
        </div>
        <button :disabled="fields.length>=32" @click="fields.push(field(''))">添加字段</button>
      </details>
      <div class="actions"><button class="primary" :disabled="!origin" @click="run(sample)">采样预览</button>
        <button @click="run(() => directory())">查询目录</button></div>
    </fieldset>

    <section>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <p v-if="message || busy" role="status" class="notice">{{ busy ? '正在处理…' : message }}</p>
      <h2>单值采集点</h2>
      <p v-if="!preview" class="muted">选择分区并采样，核对设备和字段后填写点号。已登记的流可直接查询目录。</p>
      <details v-for="row in preview?.samples" :key="row.position">
        <summary>分区 {{ row.partition }} / 位置 {{ row.position }}　
          <span v-if="row.pointer" class="danger">解析失败 {{ row.pointer }}</span>
          <span v-else>{{ row.readings[0].deviceId }}　{{ row.readings[0].timestampMillis }} ms</span>
        </summary>
        <pre>{{ row.rawJson }}</pre>
      </details>
      <form v-if="points.length" @submit.prevent="run(register)">
        <div class="scroll"><table>
          <thead><tr><th>设备</th><th>字段路径</th><th>首条样本</th><th>采集点 ID</th></tr></thead>
          <tbody><tr v-for="p in points" :key="p.deviceId+'/'+p.fieldPath">
            <td>{{ p.deviceId }}</td><td>{{ p.fieldPath }}</td><td>{{ p.value }} {{ p.unit }}</td>
            <td><input v-model.trim="p.acquisitionPointId" :disabled="busy" :aria-label="p.deviceId+' '+p.fieldPath" required maxlength="128"></td>
          </tr></tbody>
        </table></div>
        <button class="primary" :disabled="busy">登记 {{ devices.length }} 台设备、{{ points.length }} 个采集点</button>
      </form>
      <section v-if="page" aria-label="已登记目录">
        <h2>已登记目录</h2>
        <p class="muted mono">{{ page.stream.ref.sourceInstanceId }}</p>
        <div class="scroll"><table>
          <thead><tr><th>设备</th><th>字段路径</th><th>采集点 ID</th></tr></thead>
          <tbody><tr v-for="p in page.points" :key="p.acquisitionPointId">
            <td>{{ p.deviceId }}</td><td>{{ p.fieldPath }}</td><td>{{ p.acquisitionPointId }}</td>
          </tr></tbody>
        </table></div>
        <button v-if="page.nextAfter" :disabled="busy" @click="run(() => directory(true))">加载更多设备</button>
      </section>
    </section>
  </main>
</template>

<style scoped>
.acq{display:grid;grid-template-columns:minmax(320px,30%) minmax(0,1fr);max-width:1440px;margin:auto}
.acq>fieldset,.acq>section{min-width:0;padding:26px}
.acq>fieldset{background:var(--surface);border-right:1px solid var(--line);min-height:calc(100vh - 68px)}
.line{display:flex;gap:12px}
label{display:grid;gap:5px;min-width:0;flex:1;color:var(--muted);margin-bottom:12px}
input,select{width:100%;min-width:0;color:var(--ink)}
.definition,.acq section section{border-top:1px solid var(--line);margin-top:20px;padding-top:16px}
.scroll{overflow:auto;margin-bottom:16px}
table{width:100%;border-collapse:collapse;text-align:left}
th,td{padding:8px 12px;border-bottom:1px solid var(--line);overflow-wrap:anywhere}
th{background:var(--surface);color:var(--muted);font-weight:500;white-space:nowrap}
td{font-family:Consolas,monospace}
td:first-child{color:var(--cyan)}
td input{min-width:120px}
@media(max-width:800px){.acq{display:block}.acq>fieldset{min-height:auto}.acq>fieldset,.acq>section{padding:16px}}
</style>
