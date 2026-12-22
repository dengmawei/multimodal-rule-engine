import {exactFields, identity, revision} from '../preview/wire-values.js';
import {check, pointFields} from './stream.js';

function requireCatalog(ok, code) {
  if (!ok) throw new Error(code);
}

function label(value) {
  check(typeof value === 'string' && value.length <= 1024 && value.trim() && !/[\x00-\x1f\x7f-\x9f]/.test(value));
  return value;
}

// 先固定字段顺序，再比较重复页和同版重读。名称不参与点键，但属于版本内容。
function entry(item) {
  exactFields(item, ['deviceId','deviceName','pointName','field']);
  exactFields(item.field, ['fieldPath','pointCode','type','unit']);
  exactFields(item.field.type, ['kind','data']);
  label(item.field.unit);
  return {deviceId:identity(item.deviceId), deviceName:label(item.deviceName),
    pointName:label(item.pointName), ...pointFields([item.field])[0]};
}

export function parseCatalogJson(raw) {
  const value = JSON.parse(raw);
  // JSON.parse 会覆盖重复键。只扫描语法已通过的文本，并按对象核对转义后的键。
  const objects = [];
  for (const [token, name] of raw.matchAll(/("(?:[^"\\]|\\.)*")\s*:?|[{}]/gs)) {
    if (token === '{') objects.push(new Set());
    else if (token === '}') objects.pop();
    else if (token.endsWith(':')) {
      const key = JSON.parse(name);
      check(!objects.at(-1).has(key));
      objects.at(-1).add(key);
    }
  }
  return value;
}

function pageRows(page, ref, first) {
  exactFields(page, ['formatVersion','source','snapshotVersion','pageNumber','pageSize','totalPoints','items']);
  exactFields(page.source, ['spaceId','sourceInstanceId']);
  requireCatalog(page.source.spaceId === ref.spaceId && page.source.sourceInstanceId === ref.sourceInstanceId,
    'SOURCE_MISMATCH');
  const {pageNumber, pageSize, totalPoints, snapshotVersion} = page;
  revision(snapshotVersion);
  check(page.formatVersion === 1 && Number.isInteger(pageNumber) && pageNumber > 0 &&
    Number.isInteger(pageSize) && pageSize >= 1 && pageSize <= 100 &&
    Number.isInteger(totalPoints) && totalPoints >= 0 && totalPoints <= 2147483647);
  requireCatalog(snapshotVersion === first.snapshotVersion && pageSize === first.pageSize &&
    totalPoints === first.totalPoints, 'SNAPSHOT_CHANGED');
  const start = (pageNumber - 1) * pageSize;
  requireCatalog(start < Math.max(1,totalPoints) && Array.isArray(page.items) &&
    page.items.length === Math.min(pageSize,totalPoints - start), 'INCOMPLETE_PAGE');
  return page.items.map(entry);
}

function snapshot({spaceId, sourceInstanceId}, version, rows) {
  revision(version);
  const devices = new Map();
  for (const row of rows) {
    const device = devices.get(row.deviceId) ?? {name:row.deviceName, codes:new Set(), paths:new Set()};
    requireCatalog(device.name === row.deviceName, 'DEVICE_CONFLICT');
    requireCatalog(!device.codes.has(row.pointCode) && !device.paths.has(row.fieldPath), 'DUPLICATE_POINT');
    device.codes.add(row.pointCode);
    device.paths.add(row.fieldPath);
    devices.set(row.deviceId, device);
  }
  return {spaceId, sourceInstanceId, version, rows};
}

/** 续页锁定首版。仅对同内容重投或暂不可用重取一次，候选完整前不向界面发布任何行。 */
export async function readSnapshot(ref, read, progress = (number,total) => {}) {
  const pages = [];
  let first, retried = false;
  do {
    const number = pages.length + 1;
    let page;
    try {
      page = await read(number, first ? first.snapshotVersion : undefined);
    } catch (cause) {
      if (retried || cause.status !== 503 || cause.code !== 'SOURCE_UNAVAILABLE') throw cause;
      retried = true;
      await new Promise(resolve => setTimeout(resolve, 350));
      continue;
    }
    first ??= page;
    const rows = pageRows(page, ref, first);
    requireCatalog(page.pageNumber <= number, 'PAGE_GAP');
    if (page.pageNumber < number) {
      requireCatalog(JSON.stringify(rows) === JSON.stringify(pages[page.pageNumber-1]), 'PAGE_CONFLICT');
      requireCatalog(!retried, 'PAGE_GAP');
      retried = true;
      continue;
    }
    retried = false;
    pages.push(rows);
    progress(number, Math.max(1, Math.ceil(first.totalPoints / first.pageSize)));
  } while (!first || pages.length * first.pageSize < first.totalPoints);
  return snapshot(ref, first.snapshotVersion, pages.flat());
}

const header = 'formatVersion,spaceId,sourceInstanceId,snapshotVersion,deviceId,deviceName,pointCode,pointName,fieldPath,type,unit';

// v1 各列禁止控制字符，每条记录恰好一行。保留引号内的逗号及成对双引号。
function csvRow(line) {
  const cells = [];
  const field = /(?:"((?:[^"]|"")*)"|([^",]*))(?:,|$)/y;
  do {
    const match = field.exec(line);
    requireCatalog(match && cells.length < 11, 'CSV_INVALID');
    cells.push(match[2] ?? match[1].replaceAll('""','"'));
  } while (field.lastIndex < line.length);
  requireCatalog(cells.length === 11 && !line.endsWith(','), 'CSV_INVALID');
  return cells;
}

export function csvSnapshot(ref, text) {
  const [titles,...lines] = text.replace(/^\uFEFF/,'').replace(/\r?\n$/,'').split(/\r?\n/);
  requireCatalog(csvRow(titles).join(',') === header && lines.length > 0, 'CSV_INVALID');
  let version;
  const rows = lines.map(line => {
    const [format,space,source,current,deviceId,deviceName,pointCode,pointName,fieldPath,data,unit] = csvRow(line);
    requireCatalog(format === '1', 'CSV_INVALID');
    requireCatalog(space === ref.spaceId && source === ref.sourceInstanceId, 'SOURCE_MISMATCH');
    version ??= current;
    requireCatalog(version === current, 'SNAPSHOT_CHANGED');
    return entry({deviceId,deviceName,pointName,field:{fieldPath,pointCode,type:{kind:'primitive',data},unit}});
  });
  return snapshot(ref,version,rows);
}

export function compareVersion(previous, candidate) {
  if (!previous) return '首次读取';
  requireCatalog(previous.spaceId === candidate.spaceId && previous.sourceInstanceId === candidate.sourceInstanceId,
    'SOURCE_MISMATCH');
  requireCatalog(revision(candidate.version) >= revision(previous.version), 'STALE_VERSION');
  if (candidate.version !== previous.version) return '新版';
  requireCatalog(JSON.stringify(candidate.rows) === JSON.stringify(previous.rows), 'VERSION_CONFLICT');
  return '同版重读';
}

const key = row => JSON.stringify([row.deviceId, row.pointCode]);
const sameField = (a,b) => a?.fieldPath === b.fieldPath && a.type === b.type && a.unit === b.unit;

/** 先限定空间及物理实例，再按设备和点码匹配。本地目录以指定流修订为准，缺项没有删除语义。 */
export function mappingPlan(stream, local, candidate) {
  const {ref} = stream;
  requireCatalog(ref.spaceId === candidate.spaceId && ref.sourceInstanceId === candidate.sourceInstanceId,
    'SOURCE_MISMATCH');
  const fields = pointFields(stream.fields);
  const existing = new Map(local.map(row => [key(row), row]));
  const devices = new Map();
  const rows = candidate.rows.map(row => {
    const current = existing.get(key(row));
    existing.delete(key(row));
    const device = devices.get(row.deviceId) ?? {deviceId:row.deviceId, points:[]};
    const matches = sameField(fields.find(field => field.pointCode === row.pointCode), row)
      && (!current || sameField(current,row));
    const point = {fieldPath:row.fieldPath, acquisitionPointId:current?.acquisitionPointId ?? ''};
    device.points.push(point);
    devices.set(row.deviceId, device);
    return {...row, point, state:!matches ? '字段冲突' : current ? '已映射' : '待映射'};
  });
  let blocked = '';
  if (rows.some(row => row.state === '字段冲突')) blocked = '点码、路径、类型或单位与声明不符，请核对流修订。';
  else if ([...devices.values()].some(device => device.points.length !== fields.length))
    blocked = '设备缺少声明中的采集点，请补齐后整批重读。';
  const additions = new Set(rows.filter(row => row.state === '待映射').map(row => row.deviceId));
  if (additions.size > 100) blocked = '新增设备超过单批登记上限 100 台，未拆批写入。';
  const batch = [...devices.values()].filter(device => additions.has(device.deviceId));
  for (const row of existing.values()) rows.push({...row, point:row, state:'本地保留'});
  return {rows, batch, blocked};
}
