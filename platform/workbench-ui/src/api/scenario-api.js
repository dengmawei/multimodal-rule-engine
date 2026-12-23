import {exactFields, identity, revision} from '../preview/wire-values.js';

function requireValue(ok) {
  if (!ok) throw new Error('SCENARIO_RESPONSE_INVALID');
}

export function templateSource(value) {
  exactFields(value, ['templateId','templateRevision']);
  identity(value.templateId);
  revision(value.templateRevision);
  return value;
}

function definitions(rows, limit, fields, optional = []) {
  requireValue(Array.isArray(rows) && rows.length <= limit);
  const seen = new Set();
  for (const row of rows) {
    exactFields(row, fields, optional);
    requireValue(!seen.has(identity(row.id)));
    seen.add(row.id);
    for (const key of fields) {
      requireValue(typeof row[key] === 'string' && row[key].trim() && row[key].length <= 512);
    }
  }
}

// 旧修订只有展示文案，不能从文案推断范围。仅显式声明的整型参数可在套用时覆盖。
function integer(value) {
  requireValue(typeof value === 'string' && /^(0|-?[1-9]\d{0,18})$/.test(value));
  const n = BigInt(value);
  requireValue(BigInt.asIntN(64, n) === n);
  return n;
}

export function inRange(range, value) {
  try {
    const n = integer(value);
    return integer(range.min) <= n && n <= integer(range.max);
  } catch { return false; }
}

export function declarations(version) {
  definitions(version.inputs, 128, ['id','label','type','requirement']);
  definitions(version.parameters, 128, ['id','label','type','defaultValue','constraint'], ['range']);
  for (const param of version.parameters) {
    if (!Object.hasOwn(param,'range')) continue;
    exactFields(param.range, ['min','max','unit','nodeId']);
    identity(param.range.nodeId);
    requireValue(typeof param.range.unit === 'string' && param.range.unit.length <= 32);
    requireValue(param.type === 'INT64' && inRange(param.range, param.defaultValue));
  }
  definitions(version.outputs, 128, ['id','label','type','description']);
}

// 目录状态属于模板整体，停用同时约束全部历史修订。
export function scenarioDirectory(value, space) {
  exactFields(value, ['spaceId','items']);
  requireValue(value.spaceId === space && Array.isArray(value.items) && value.items.length <= 200);
  const ids = new Set();
  for (const item of value.items) {
    exactFields(item, ['templateId','name','state','currentRevision','revisions'], ['canDisable']);
    if (Object.hasOwn(item,'canDisable')) requireValue(typeof item.canDisable === 'boolean');
    requireValue(!ids.has(identity(item.templateId)));
    ids.add(item.templateId);
    requireValue(typeof item.name === 'string' && item.name.trim() && item.name.length <= 256);
    requireValue(['ACTIVE','DISABLED'].includes(item.state));
    requireValue(Array.isArray(item.revisions) && item.revisions.length <= 100);
    const versions = new Set();
    for (const version of item.revisions) {
      exactFields(version, ['revision','inputs','parameters','outputs']);
      revision(version.revision);
      requireValue(!versions.has(version.revision));
      versions.add(version.revision);
      declarations(version);
    }
    requireValue(versions.has(item.currentRevision));
  }
  return value.items;
}

/** 套用和另存均由服务端按当前调用者创建独立草稿。另存只引用已经保存的实例修订。 */
export function draftRequest(requestId, title, source, copyFrom = null, overrides = [], version = null) {
  const {templateId, templateRevision} = source;
  const input = {requestId:identity(requestId), title:title.trim(),
    ...templateSource({templateId, templateRevision})};
  requireValue(input.title && input.title.length <= 256);
  requireValue(Array.isArray(overrides) && overrides.length <= 128);
  if (overrides.length) {
    requireValue(!copyFrom && version?.revision === templateRevision);
    const seen = new Set();
    input.overrides = Object.freeze(overrides.map(({id,value}) => {
      const param = version.parameters.find(row => row.id === id);
      requireValue(!seen.has(id) && param?.type === 'INT64' && inRange(param.range,value));
      seen.add(id);
      return Object.freeze({id,value});
    }));
  }
  if (copyFrom) {
    revision(copyFrom.revision);
    input.copyFrom = Object.freeze({graphId:identity(copyFrom.graphId), revision:copyFrom.revision});
  }
  return Object.freeze(input);
}

export function draftReceipt(row, space, input) {
  const fields = ['spaceId','requestId','templateId','templateRevision','copyFrom','graphId','resultRevision'];
  if (input.overrides) fields.push('overrides');
  exactFields(row, fields);
  requireValue(row.spaceId === space && row.requestId === input.requestId &&
    row.templateId === input.templateId && row.templateRevision === input.templateRevision);
  // 老服务若忽略覆盖，不能把回落为默认值的草稿当成已确认的本次套用。
  if (input.overrides) {
    const expected = new Map(input.overrides.map(p => [p.id,p.value]));
    requireValue(Array.isArray(row.overrides) && row.overrides.length === expected.size);
    for (const entry of row.overrides) {
      exactFields(entry, ['id','value']);
      requireValue(expected.has(entry.id) && expected.get(entry.id) === entry.value);
      expected.delete(entry.id);
    }
  }
  if (input.copyFrom) {
    exactFields(row.copyFrom, ['graphId','revision']);
    requireValue(row.copyFrom.graphId === input.copyFrom.graphId && row.copyFrom.revision === input.copyFrom.revision
      && row.graphId !== input.copyFrom.graphId);
  } else requireValue(row.copyFrom === null);
  identity(row.graphId);
  revision(row.resultRevision);
  return row;
}

export class ScenarioApi {
  constructor(client, space) {
    this.client = client;
    this.space = identity(space);
    this.path = '/api/workbench/spaces/' + this.space;
  }

  directory() {
    return this.client.checked(this.client.call(this.path + '/scenario-templates'),
      value => scenarioDirectory(value, this.space));
  }

  create(input, version = null) {
    const body = draftRequest(input.requestId, input.title, input, input.copyFrom, input.overrides, version);
    return this.client.checked(this.client.call(this.path + '/scenario-drafts', 'POST', body),
      row => draftReceipt(row, this.space, body));
  }

  query(input) {
    return this.client.checked(this.client.call(this.path + '/scenario-draft-requests/' + identity(input.requestId)),
      row => draftReceipt(row, this.space, input));
  }

  // 停用作用于整个模板。按当前发布修订做并发检查，不能误将浏览的历史版作为最新修订。
  disable({requestId, templateId, currentRevision}, checking) {
    identity(requestId);
    identity(templateId);
    revision(currentRevision);
    const call = checking
      ? this.client.call(this.path + '/scenario-disable-requests/' + requestId)
      : this.client.call(this.path + '/scenario-templates/' + templateId + '/disable', 'POST',
        {requestId, currentRevision});
    return this.client.checked(call, row => {
      exactFields(row, ['spaceId','requestId','templateId','currentRevision','state']);
      requireValue(row.spaceId === this.space && row.requestId === requestId && row.templateId === templateId &&
        row.currentRevision === currentRevision && row.state === 'DISABLED');
      return row;
    });
  }
}
