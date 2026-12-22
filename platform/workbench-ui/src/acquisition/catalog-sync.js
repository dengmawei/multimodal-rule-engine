import {ref, shallowRef} from 'vue';
import {canonicalWireValue} from '../preview/wire-values.js';
import {compareVersion, csvSnapshot, mappingPlan, parseCatalogJson, readSnapshot} from './source-catalog.js';
import {check, pointFields} from './stream.js';

const failures = {
  CSV_INVALID:'CSV 表头或行格式不符，请使用 v1 设备测点目录。',
  FILE_LIMIT:'文件超过 4 MiB，请核对文件。',
  PAGE_GAP:'目录断页，请从第 1 页重新同步。',
  INCOMPLETE_PAGE:'本页不完整，请从第 1 页重新同步。',
  PAGE_CONFLICT:'重复页内容冲突，请核对来源。',
  SOURCE_MISMATCH:'空间或来源实例不符，不能按同码设备合并。',
  SNAPSHOT_CHANGED:'目录修订或分页信息变化，请重新读取完整版本。',
  DEVICE_CONFLICT:'同一设备存在不同名称，请先修正目录。',
  DUPLICATE_POINT:'同一设备存在重复点码或路径，请先修正目录。',
  STALE_VERSION:'旧版迟到，已拒绝。请取最新版本。',
  VERSION_CONFLICT:'同版内容冲突，请核对排序和内容并升版。',
  SOURCE_UNAVAILABLE:'来源暂不可用，请稍后重新同步。',
  STREAM_REVISION_CONFLICT:'已登记声明不同，请返回采样页读取原声明或修改修订。',
  RESPONSE_INVALID:'响应与当前来源、修订或目录格式不符。',
  RESULT_UNKNOWN:'连接中断或超时，请核对服务后重试。'
};

// 本地目录使用设备游标。只有首查明确未登记时才按空目录处理，续页失败一律放弃整次读取。
export async function registeredRows(api, stream) {
  const fields = canonicalWireValue(pointFields(stream.fields));
  const rows = [], ids = new Set(), devices = new Set();
  let after = null;
  do {
    let page;
    try {
      page = await api.catalog(stream.ref, after);
    } catch (cause) {
      if (after === null && cause.status === 404 && cause.code === 'STREAM_NOT_FOUND') return [];
      throw cause;
    }
    if (canonicalWireValue(page.fields) !== fields) throw new Error('STREAM_REVISION_CONFLICT');
    for (const row of page.rows) {
      check(!ids.has(row.acquisitionPointId) && !devices.has(row.deviceId));
      ids.add(row.acquisitionPointId);
      rows.push(row);
    }
    for (const row of page.rows) devices.add(row.deviceId);
    after = page.nextAfter;
  } while (after);
  return rows;
}

async function fileSnapshot(ref, file) {
  if (file.size > 4 * 1024 * 1024) throw new Error('FILE_LIMIT');
  const text = new TextDecoder('utf-8',{fatal:true}).decode(await file.arrayBuffer());
  if (/\.csv$/i.test(file.name)) return csvSnapshot(ref,text);
  if (!/\.jsonl$/i.test(file.name)) throw new Error('CSV_INVALID');
  const lines = text.trimEnd().split(/\r?\n/);
  let index = 0;
  const candidate = await readSnapshot(ref, () => {
    if (index >= lines.length) throw new Error('PAGE_GAP');
    const line = lines[index++];
    check(line.length <= 1048576);
    return parseCatalogJson(line);
  });
  check(index === lines.length && candidate.rows.length);
  return candidate;
}

export function useCatalogSync(api, settings, devices, busy, error, notice, clearMessages) {
  const active = ref(false), local = shallowRef([]), plan = ref(null), progress = ref('');
  // 仅在空间会话内记录每个来源最近完整读取的版本。授权目录仍以服务回读或整批回执为准。
  const versions = new Map();
  const lastVersion = ref('');
  let generation = 0;

  function reset() {
    generation++;
    active.value = false;
    plan.value = null;
    local.value = [];
    lastVersion.value = '';
    progress.value = '';
  }

  async function load(mode = 'local', file = null) {
    if (busy.value) return;
    const ticket = ++generation;
    const stream = settings.value.stream;
    const source = stream.ref.sourceInstanceId;
    active.value = true;
    clearMessages();
    devices.value = [];
    plan.value = null;
    progress.value = '';
    lastVersion.value = versions.get(source)?.version ?? '';
    busy.value = 'catalog';
    try {
      let candidate;
      if (mode === 'external') {
        candidate = await readSnapshot(stream.ref, (number,version) => {
          check(ticket === generation);
          return api.sourcePage(stream.ref, number, version);
        }, (number,total) => {
          if (ticket === generation) progress.value = '已取 ' + number + ' / ' + total + ' 页';
        });
      } else if (mode === 'file') candidate = await fileSnapshot(stream.ref,file);
      if (ticket !== generation) return;

      const versionState = candidate && compareVersion(versions.get(source), candidate);
      const rows = await registeredRows(api,stream);
      if (ticket !== generation) return;
      local.value = rows;
      if (!candidate) return;

      const result = mappingPlan(stream,rows,candidate);
      versions.set(source,candidate);
      lastVersion.value = candidate.version;
      plan.value = {...result, versionState, mode};
      if (!result.blocked) devices.value = plan.value.batch;
    } catch (cause) {
      if (ticket !== generation) return;
      if ([401,403].includes(cause.status)) {
        local.value = [];
        error.value = '目录读取未授权，请核对空间和来源权限。';
      } else {
        error.value = (failures[cause.code ?? cause.message] ?? '读取失败，请核对 v1 目录和服务状态。') +
          ' 本次未登记。';
      }
    } finally {
      if (ticket === generation) busy.value = '';
    }
  }

  function confirmed() {
    if (!plan.value) return;
    const added = plan.value.rows.filter(row => row.state === '待映射');
    local.value = [...local.value, ...added.map(row => ({...row, acquisitionPointId:row.point.acquisitionPointId}))];
    for (const row of added) row.state = '已映射';
    devices.value = [];
    notice.value += ' 一级映射已确认。';
  }

  return {active, local, plan, progress, lastVersion, reset, load, confirmed};
}
