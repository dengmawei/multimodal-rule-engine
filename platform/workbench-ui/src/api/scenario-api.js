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

function definitions(rows, limit, fields) {
  requireValue(Array.isArray(rows) && rows.length <= limit);
  const seen = new Set();
  for (const row of rows) {
    exactFields(row, fields);
    requireValue(!seen.has(identity(row.id)));
    seen.add(row.id);
    for (const key of fields) {
      requireValue(typeof row[key] === 'string' && row[key].trim() && row[key].length <= 512);
    }
  }
}

// 固定修订的声明只用于展示，不把权限、节点配置或运行状态转交给实例。
// 目录状态属于模板整体，停用同时约束全部历史修订。
export function scenarioDirectory(value, space) {
  exactFields(value, ['spaceId','items']);
  requireValue(value.spaceId === space && Array.isArray(value.items) && value.items.length <= 200);
  const ids = new Set();
  for (const item of value.items) {
    exactFields(item, ['templateId','name','state','currentRevision','revisions']);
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
      definitions(version.inputs, 128, ['id','label','type','requirement']);
      definitions(version.parameters, 128, ['id','label','type','defaultValue','constraint']);
      definitions(version.outputs, 128, ['id','label','type','description']);
    }
    requireValue(versions.has(item.currentRevision));
  }
  return value.items;
}

/** 套用和另存均由服务端按当前调用者创建独立草稿。另存只引用已经保存的实例修订。 */
export function draftRequest(requestId, title, source, copyFrom = null) {
  const {templateId, templateRevision} = source;
  const input = {requestId:identity(requestId), title:title.trim(),
    ...templateSource({templateId, templateRevision})};
  requireValue(input.title && input.title.length <= 256);
  if (copyFrom) {
    revision(copyFrom.revision);
    input.copyFrom = Object.freeze({graphId:identity(copyFrom.graphId), revision:copyFrom.revision});
  }
  return Object.freeze(input);
}

export function draftReceipt(row, space, input) {
  exactFields(row, ['spaceId','requestId','templateId','templateRevision','copyFrom','graphId','resultRevision']);
  requireValue(row.spaceId === space && row.requestId === input.requestId &&
    row.templateId === input.templateId && row.templateRevision === input.templateRevision);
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

  create(input) {
    const body = draftRequest(input.requestId, input.title, input, input.copyFrom);
    return this.client.checked(this.client.call(this.path + '/scenario-drafts', 'POST', body),
      row => draftReceipt(row, this.space, body));
  }

  query(input) {
    return this.client.checked(this.client.call(this.path + '/scenario-draft-requests/' + identity(input.requestId)),
      row => draftReceipt(row, this.space, input));
  }
}
