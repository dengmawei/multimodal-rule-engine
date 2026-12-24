import {sameStream, validId} from '../../acquisition/stream.js';
import {bindingConfirmed, mismatch} from '../../assets/model.js';
import {canonicalWireValue} from '../../preview/wire-values.js';

// 压差由同一设备、同一流修订的两个压力值产生。直报仍占消费席位，不能同时生产。
function inspect(asset) {
  const point = code => asset.points.find(p => p.pointCode === code);
  if (point('delta')?.binding || point('dp')?.binding) return {issue:'直报压差'};
  const pair = [point('inlet'),point('outlet')];
  if (pair.some(p => !p)) return {issue:'缺少进出口角色'};
  if (pair.some(p => p.type !== 'FLOAT64' || p.unit !== 'MPa')) return {issue:'压力类型或单位不符'};
  const [a,b] = pair.map(p => p.binding);
  if (!a && !b) return {issue:'进出口均未绑定'};
  if (!a || !b) return {issue:!a?'缺入口':'缺出口',missing:!a?pair[0]:pair[1],peer:a || b};
  if (a.deviceId !== b.deviceId || !sameStream(a.stream,b.stream)) return {issue:'设备或流修订不一致'};
  if (a.fieldPath === b.fieldPath || a.acquisitionPointId === b.acquisitionPointId)
    return {issue:'进出口重复'};
  return {pair};
}

export function pressureGroups(directory) {
  const assets = new Map(directory.assets.map(a => [a.assetId,a]));
  return directory.groups.map(({groupId,revision,members}) => ({
    groupId,revision,rows:members.map(id => {
      const asset = assets.get(id);
      return {id,asset,groupId,...inspect(asset)};
    })
  }));
}

// 缺绑时按另一端的来源和设备分页定位。目录漏项或游标循环均不能生成写请求。
export async function findPeer(api, row) {
  const seen = new Set();
  let after = null;
  do {
    const page = await api.catalog(row.peer.stream,after);
    const device = page.rows.filter(p => p.deviceId === row.peer.deviceId);
    if (device.length) {
      const match = device.filter(p => !mismatch(row.missing,p) &&
        p.fieldPath !== row.peer.fieldPath && p.acquisitionPointId !== row.peer.acquisitionPointId);
      if (match.length === 1) return match[0];
      break;
    }
    after = page.nextAfter;
    if (seen.has(after)) break;
    seen.add(after);
  } while (after);
  throw new Error('PEER_NOT_FOUND');
}

export function checkRepair(directory, command, receipt) {
  const asset = directory.assets.find(a => a.assetId === command.id);
  const point = asset?.points.find(p => p.businessPointId === command.body.businessPointId);
  return asset?.revision === receipt.revision && BigInt(receipt.revision) === BigInt(command.expectedRevision)+1n &&
    bindingConfirmed(null,point?.binding,command.body);
}

export const periods = [15,20,30];
export function effectivePeriod(settings, groupId, id) {
  const value = settings.pumps.get(id);
  if (value === 'default') return {seconds:15,source:'恢复默认'};
  if (value != null) return {seconds:value,source:'单泵覆盖'};
  const group = settings.groups.get(groupId);
  return group == null ? {seconds:15,source:'方案默认'} : {seconds:group,source:'机组继承'};
}

export function settingsFrom(saved) {
  const groups = new Map(), pumps = new Map();
  for (const group of saved?.sources ?? []) {
    if (periods.includes(group.seconds)) groups.set(group.id,group.seconds);
  }
  for (const row of saved?.members ?? []) {
    if (row.source === '单泵覆盖' && periods.includes(row.seconds)) pumps.set(row.id,row.seconds);
    if (row.source === '恢复默认') pumps.set(row.id,'default');
  }
  return {groups,pumps};
}

// 范围和来源修订一起保存。补绑、换绑、成员变化都要求重新确认，不能从旧方案继承排除决定。
export function buildScope(groups, split, excluded, settings, saved) {
  const rows = groups.flatMap(g => g.rows);
  const seen = new Set(), duplicates = new Set();
  for (const {id} of rows) {
    if (seen.has(id)) duplicates.add(id);
    seen.add(id);
  }
  const ready = rows.filter(r => !r.issue);
  const selected = ready.filter(r => !excluded.has(r.id));
  const blocked = rows.filter(r => r.issue && !excluded.has(r.id));
  const members = selected.map(({id,asset,groupId,pair}) => ({
    id,groupId,revision:asset.revision,
    points:pair.map(p => [p.businessPointId,p.binding.bindingRevision]),
    ...effectivePeriod(settings,groupId,id)
  }));
  const sources = groups.map(g => ({id:g.groupId,revision:g.revision,seconds:settings.groups.get(g.groupId) ?? null}));
  const plans = (split ? groups.map(g => ({source:g.groupId,
    members:members.filter(m => m.groupId === g.groupId).map(m => m.id)}))
    : [{source:null,members:members.map(m => m.id)}]).filter(p => p.members.length);
  const scope = {split,sources,members,plans,excluded:rows.filter(r => excluded.has(r.id)).map(r => r.id)};
  const previous = new Map((saved?.members ?? []).map(m => [m.id,m]));
  const ids = new Set(members.map(m => m.id));
  const added = members.filter(m => !previous.has(m.id)).map(m => m.id);
  const removed = [...previous.keys()].filter(id => !ids.has(id));
  const changed = members.filter(m => previous.has(m.id) &&
    canonicalWireValue(m) !== canonicalWireValue(previous.get(m.id))).map(m => m.id);
  return {scope,rows,ready,blocked,duplicates:[...duplicates],added,removed,changed,
    allowed:!!members.length && !blocked.length && !duplicates.size};
}

export function targetsFor(scope, prefix) {
  return scope.plans.map(p => ({id:scope.split ? prefix+'-'+p.source : prefix,members:p.members}));
}

export function sameMembers(group, target) {
  const expected = new Set(target.members);
  return group?.members.length === expected.size && group.members.every(id => expected.has(id));
}

// 只创建新组。服务端按组独立提交，未知结果只读回查，不以新修订覆盖已有组。
export async function createGroups(api, targets, verify, current) {
  const results = [];
  if (targets.some(t => !validId(t.id)) || new Set(targets.map(t => t.id)).size !== targets.length)
    throw new Error('INVALID_GROUP');
  for (const target of targets) {
    const {id,members} = target;
    let sent = false;
    try {
      const directory = await api.read();
      if (!current()) break;
      if (!directory.writable || !verify(directory)) throw new Error('STALE');
      if (directory.groups.some(g => g.groupId === id)) {
        results.push({id,status:'已占用'});
        continue;
      }

      sent = true;
      const receipt = await api.change({kind:'groups',id,expectedRevision:'0',body:{members}});
      const fresh = await api.read();
      const group = fresh.groups.find(g => g.groupId === id);
      if (receipt.revision !== '1' || group?.revision !== receipt.revision ||
          !sameMembers(group,target) || !verify(fresh)) throw new Error('MISMATCH');
      results.push({id,status:'已确认',revision:receipt.revision});
    } catch (error) {
      if ([401,403].includes(error.status)) throw error;
      if (sent && error.status === 409) {
        results.push({id,status:'修订冲突'});
        continue;
      }
      results.push({id,status:sent?'待查证':'预检失效'});
      break;
    }
  }
  return results;
}
