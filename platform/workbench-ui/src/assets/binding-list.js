import {identity, revision} from '../preview/wire-values.js';
import {check, streamRef} from '../acquisition/stream.js';
import {locateRows} from '../acquisition/directory.js';
import {bindingConfirmed, bindingMatches, mismatch} from './model.js';

export const columns = ['spaceId','sourceInstanceId','streamId','streamRevision','parserRevision',
  'deviceId','pointCode','acquisitionPointId','assetId','businessPointId','assetRevision'];

const sourceKey = (stream, device, code) =>
  JSON.stringify([stream.spaceId,stream.sourceInstanceId,device,code]);
const targetKey = row => JSON.stringify([row.assetId,row.businessPointId]);

function duplicates(rows, key) {
  const seen = new Set(), repeated = new Set();
  for (const row of rows) {
    const id = key(row);
    if (seen.has(id)) repeated.add(id);
    seen.add(id);
  }
  return repeated;
}

// Excel 只提供定位线索。设备字段、类型和单位取自同一授权来源的精确流修订，不能从点号推断。
export async function preflight(data, rows, api, active) {
  check(rows.length > 0 && rows.length <= 500);
  const catalogs = new Map();
  for (const row of rows) {
    for (const name of columns) identity(row[name]);
    revision(row.assetRevision);
    const ref = streamRef(row,data.spaceId);
    const key = JSON.stringify(ref);
    if (catalogs.has(key)) continue;
    const page = await locateRows(api,ref,() => false,active);
    const points = new Map(page.rows.map(p => [p.acquisitionPointId,p]));
    check(points.size === page.rows.length &&
      !duplicates(page.rows,p => sourceKey(ref,p.deviceId,p.pointCode)).size);
    catalogs.set(key,points);
  }

  const assets = new Map(), occupied = new Set();
  for (const asset of data.assets) {
    assets.set(asset.assetId,asset);
    for (const {binding,pointCode} of asset.points) {
      if (binding) occupied.add(sourceKey(binding.stream,binding.deviceId,pointCode));
    }
  }

  const origin = row => sourceKey(row,row.deviceId,row.pointCode);
  const sources = duplicates(rows,origin), targets = duplicates(rows,targetKey);
  return rows.map((row,index) => {
    const stream = streamRef(row,data.spaceId);
    const input = catalogs.get(JSON.stringify(stream)).get(row.acquisitionPointId);
    const asset = assets.get(row.assetId);
    const point = asset?.points.find(p => p.businessPointId === row.businessPointId);
    const body = {stream,businessPointId:row.businessPointId,deviceId:row.deviceId,
      acquisitionPointId:row.acquisitionPointId,fieldPath:input?.fieldPath};
    const unchanged = bindingMatches(point?.binding,body);
    const reason = targets.has(targetKey(row)) ? '业务点重复' :
      sources.has(origin(row)) ? '采集点重复' :
      !point ? '业务点不存在' :
      !input || row.deviceId !== input.deviceId || row.pointCode !== input.pointCode ? '一级映射不符' :
      mismatch(point,input) || (unchanged ? '无变化' :
      row.assetRevision !== asset.revision ? '实例修订已过时' :
      occupied.has(origin(row)) ? '采集点已占用' : '');
    return {line:index+2, row, before:point?.binding, body, reason,
      action:reason || (point.binding ? '换绑' : '新增')};
  });
}

// 授权服务复核全空间占用。行号、动作或字段不一致时保留其他可提交行，不使用旧预检授权写入。
export function reconcile(items, checks) {
  check(Array.isArray(checks) && checks.length === items.length);
  return items.map((item,i) => {
    const {line,code,fieldPath} = checks[i];
    check(line === item.line);
    const expected = item.reason === '无变化' ? 'UNCHANGED' : item.before ? 'REPLACE' : 'ADD';
    if (code === expected && fieldPath === item.body.fieldPath) return item;
    if (item.reason && item.reason !== '无变化') return item;
    const reason = code === 'POINT_PRODUCER_CONFLICT' ? '业务点已有规则来源或预留' :
      code === 'SOURCE_OCCUPIED' ? '采集点已占用' :
      code === 'ASSET_REVISION_CONFLICT' ? '实例修订已过时' : '目录不一致，请刷新后预检';
    return {...item,reason,action:reason};
  });
}

// 当前服务只提供单点事务。按原行序串行推进同一实例的修订，首个失败即停，不回滚或重发已提交的行。
export async function commitBindings(api, selected, active, progress) {
  check(selected.length && selected.every(item => !item.reason));
  const revisions = new Map();
  for (const {row,body,line} of selected) {
    check(active());
    progress(line);
    const id = row.assetId;
    const expectedRevision = revisions.get(id) ?? row.assetRevision;
    const result = await api.change({kind:'bindings',id,expectedRevision,body});
    check(revision(result.revision) === revision(expectedRevision)+1n);
    revisions.set(id,result.revision);
  }

  check(active());
  progress(null);
  const fresh = await api.read();
  const assets = new Map(fresh.assets.map(a => [a.assetId,a]));
  for (const {row,before,body} of selected) {
    const asset = assets.get(row.assetId);
    const point = asset?.points.find(p => p.businessPointId === row.businessPointId);
    check(asset?.revision === revisions.get(row.assetId) && bindingConfirmed(before,point?.binding,body));
  }
  return fresh;
}
