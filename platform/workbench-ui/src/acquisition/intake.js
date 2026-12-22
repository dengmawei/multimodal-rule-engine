import {computed, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {batchError, registrationRows, streamRef} from './stream.js';
import {compareBatch, locateRows} from './directory.js';
import {observation} from './observation.js';
import {previewLayout} from './layout-preview.js';
import {registeredRows, useCatalogSync} from './catalog-sync.js';

function newSettings(space, origin) {
  return {
    partition: origin.partitions[0], start: '0', limit: 2,
    stream: {
      formatVersion: 1,
      ref: {spaceId: space, sourceInstanceId: origin.sourceInstanceId,
        streamId: 'pump-temperature', streamRevision: '1', parserRevision: '3'},
      fields: ['de', 'nde'].map(code => ({
        fieldPath: 'properties.' + code, pointCode: code, type: {kind:'primitive', data:'FLOAT64'}, unit:'℃'
      }))
    }
  };
}

function problem(cause) {
  if ([401, 403].includes(cause.status)) return '无权执行此操作，请核对空间与采集权限。';
  return ({
    POSITION_OUT_OF_RANGE: '位置已超出分区范围，请调整起始位置。',
    SAMPLE_LIMIT: '报文超过预览限制，请减少采样条数。',
    STREAM_NOT_FOUND: '此修订尚未登记，请核对流 ID 和修订号。',
    STREAM_REVISION_CONFLICT: '流声明与已有修订冲突，整批未登记。请使用新修订。',
    ACQUISITION_POINT_CONFLICT: '采集点 ID 冲突，整批未登记。请核对点号和设备字段。',
    SOURCE_INSTANCE_CHANGED: '来源实例已变化，旧预览已失效。请刷新来源并重新采样。',
    SOURCE_UNAVAILABLE: 'Kafka 来源暂不可用，请稍后重试。',
    RESPONSE_INVALID: '返回内容与来源或修订不匹配，请重新核对。',
    INVALID_UTF8: '报文无法按 UTF-8 解码。',
    EMPTY_RECORD: '来源包含空报文。'
  })[cause.code] ?? '请求未完成，请核对输入及服务状态。';
}

// 切换主题、重新核对实例或修改任一声明即作废整批预览。迟到响应不能恢复旧登记资格。
export function useIntake(api, signal) {
  const topics = ref([]), topic = ref(''), origin = shallowRef(null), settings = ref(null);
  const samples = shallowRef([]), devices = ref([]), busy = ref(''), error = ref(''), notice = ref('');
  const unresolved = shallowRef(null), conflicts = ref([]), readOnly = ref(false);
  const observed = shallowRef(null), lastSample = shallowRef(null);
  const locked = computed(() => ['write','check'].includes(busy.value) || !!unresolved.value);
  const validStream = computed(() => {
    // 当前目录与登记只核对 v1 声明，v2 试读不进入写入和目录同步路径。
    if (settings.value?.stream.layout) return null;
    try { return streamRef(settings.value.stream.ref, api.space); } catch { return null; }
  });
  let generation = 0, controller;

  function clearMessages() {
    error.value = '';
    notice.value = '';
    conflicts.value = [];
  }

  const sync = useCatalogSync(api, settings, devices, busy, error, notice, clearMessages);
  function invalidate() {
    generation++;
    sync.reset();
    controller?.abort();
    busy.value = '';
    samples.value = [];
    devices.value = [];
    clearMessages();
  }
  function toggleSync() {
    if (busy.value || locked.value || !validStream.value) return;
    const opening = !sync.active.value;
    invalidate();
    if (opening) void sync.load();
  }
  watch(settings, invalidate, {deep:true, flush:'sync'});
  // 起始位置、条数变化允许回看上一次成功读数，但不能沿用登记资格。
  watch(() => JSON.stringify([settings.value?.stream, settings.value?.partition]), () => {
    lastSample.value = null;
  }, {flush:'sync'});
  onBeforeUnmount(invalidate);

  function fail(cause) {
    if (cause.code === 'SOURCE_INSTANCE_CHANGED' || [401,403].includes(cause.status)) {
      observed.value = null;
      origin.value = null;
      settings.value = null;
      if ([401,403].includes(cause.status)) {
        topics.value = [];
        topic.value = '';
      }
    }
    error.value = problem(cause);
  }

  async function refresh(chosen = '') {
    if (locked.value) return;
    observed.value = chosen ? null : observation(null, observed.value, Date.now());
    origin.value = null;
    settings.value = null;
    invalidate();
    const ticket = generation;
    busy.value = 'source';
    try {
      if (!chosen) {
        const previous = topic.value;
        topics.value = [];
        topic.value = '';
        const allowed = await api.topics();
        if (ticket !== generation) return;
        topics.value = allowed;
        if (!allowed.includes(previous)) observed.value = null;
        chosen = allowed.includes(previous) ? previous : allowed[0];
        if (!chosen) {
          observed.value = null;
          notice.value = '当前空间没有可用的 Kafka 主题。';
          return;
        }
      }
      if (!topics.value.includes(chosen)) return;
      topic.value = chosen;
      const result = await api.source(chosen);
      if (ticket !== generation) return;
      observed.value = observation({spaceId:api.space, ...result}, observed.value, Date.now());
      origin.value = result;
      readOnly.value = false;
      settings.value = newSettings(api.space, result);
    } catch (cause) {
      if (ticket === generation) fail(cause);
    } finally {
      if (ticket === generation) busy.value = '';
    }
  }

  async function loadStream() {
    if (!validStream.value || locked.value) return;
    invalidate();
    const ticket = generation;
    busy.value = 'stream';
    try {
      const {fields} = await api.catalog(validStream.value);
      if (ticket !== generation) return;
      settings.value.stream.fields = fields.map(field => ({...field, type:{kind:'primitive', data:field.type}}));
      notice.value = '已读回该修订的字段声明，请重新采样。';
    } catch (cause) {
      if (ticket === generation) fail(cause);
    } finally {
      if (ticket === generation) busy.value = '';
    }
  }

  async function preview() {
    if (locked.value || !origin.value) return;
    invalidate();
    const ticket = generation;
    busy.value = 'preview';
    controller = new AbortController();
    try {
      const snapshot = JSON.parse(JSON.stringify(settings.value));
      const readSignal = AbortSignal.any([signal, controller.signal]);
      const records = snapshot.stream.layout
        ? await previewLayout(api, origin.value, snapshot, readSignal)
        : await api.preview(origin.value, snapshot, readSignal);
      if (ticket !== generation) return;
      if (!records.length) {
        notice.value = '此位置暂无已提交的报文，请调整分区或起始位置。';
        return;
      }
      samples.value = records;
      if (records.some(row => row.error)) {
        error.value = '本批有异常报文，已停止登记。请核对标记为异常的样本。';
        return;
      }
      lastSample.value = records.at(-1);
      if (snapshot.stream.layout) return;

      // 未登记的流没有目录，仍允许首批登记。读取拒绝、修订不符等情况不得按空目录处理。
      const page = await api.catalog(snapshot.stream.ref).catch(cause => {
        if (cause.code === 'STREAM_NOT_FOUND') return {rows:[]};
        throw cause;
      });
      if (ticket !== generation) return;
      devices.value = registrationRows(records, snapshot.stream.fields, page.rows);
    } catch (cause) {
      if (ticket === generation) fail(cause);
    } finally {
      if (ticket === generation) busy.value = '';
    }
  }

  // 服务的幂等边界是同一修订下完全相同的设备字段与点号。未知时冻结原批次，先查目录。
  async function verify(batch = unresolved.value) {
    if (!batch || busy.value === 'check') return;
    const ticket = generation;
    busy.value = 'check';
    try {
      // 同步查证同时复核字段声明，不能只凭相同路径和点号确认另一份声明。
      const result = sync.active.value ? {rows:await registeredRows(api, batch.stream)} :
        await locateRows(api, batch.stream.ref,
          rows => compareBatch(rows, batch.devices).confirmed, () => ticket === generation);
      if (ticket !== generation) return;
      const compared = compareBatch(result.rows, batch.devices);
      conflicts.value = compared.conflicts;
      if (unresolved.value && compared.confirmed) {
        unresolved.value = null;
        notice.value = '目录已包含本批全部设备与采集点。';
        sync.confirmed();
      } else if (unresolved.value) {
        notice.value = '尚未确认整批登记结果，请稍后再查或重试原批次。';
      }
    } catch (cause) {
      if (ticket === generation && unresolved.value) notice.value = '暂时无法查证，请保留原批次。';
    } finally {
      if (ticket === generation) busy.value = '';
    }
  }

  async function register(rows) {
    if (busy.value || readOnly.value || !devices.value.length) return;
    if (!unresolved.value && batchError(rows)) return;
    const batch = unresolved.value ?? {
      origin: origin.value, stream: JSON.parse(JSON.stringify(settings.value.stream)),
      devices: rows.map(({deviceId, points}) => ({deviceId, points: points.map(point => ({...point}))}))
    };
    clearMessages();
    const ticket = generation;
    busy.value = 'write';
    try {
      const receipt = await api.register(batch.origin, batch.stream, batch.devices);
      if (ticket !== generation) return;
      unresolved.value = null;
      const count = receipt.reduce((n, device) => n + device.points.length, 0);
      notice.value = '已确认登记 ' + receipt.length + ' 台设备、' + count + ' 个单值点。';
      sync.confirmed();
    } catch (cause) {
      if (ticket !== generation) return;
      if (unresolved.value && cause.status >= 400 && cause.status < 500) {
        // 重试被拒不能推翻首次提交。保留原意图，仍可按原修订查证。
        readOnly.value = true;
        notice.value = '重试未获确认，首次登记结果仍待核实。';
      } else if (!cause.status || cause.status < 400 || cause.status >= 500 || cause.code === 'RESULT_UNKNOWN') {
        unresolved.value = batch;
        notice.value = '登记结果待核实，请先查证原批次。';
      } else {
        unresolved.value = null;
        if (cause.status === 403) readOnly.value = true;
        if (cause.code === 'SOURCE_INSTANCE_CHANGED') fail(cause);
        else error.value = problem(cause);
        if (cause.code === 'ACQUISITION_POINT_CONFLICT') await verify(batch);
      }
    } finally {
      if (ticket === generation) busy.value = '';
    }
  }
  return {topics, topic, origin, observed, settings, samples, lastSample, devices, busy, locked, validStream, error, notice,
    conflicts, unresolved, readOnly, refresh, loadStream, preview, register, verify, clearMessages, sync, toggleSync};
}
