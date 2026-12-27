import {configForPage} from '../configuration-wire.js';
import {sourceKey, upstreamFields} from '../form-model.js';
import {canonicalWireValue, exactFields, identity, revision} from '../../preview/wire-values.js';
import {pointScope,verifyPointChoices} from './point-scope.js';
import {checkPublication,publicationProfile} from './publication.js';

export const operatorType = 'gewu.result.publish';
export const policies = {EVERY_RESULT:'每次', ON_CHANGE:'按变化', PERIODIC:'按周期'};
const metadata = new Set(['sampleGroup','changedRoles','fieldTimes','fieldErrors','pointId']);
const positive = n => Number.isSafeInteger(n) && n > 0;

function scalar(type) {
  if (['BOOLEAN','STRING','INT32','INT64','FLOAT64','TIMESTAMP','BYTES'].includes(type)) return true;
  const decimal = /^DECIMAL:([1-9]\d{0,4}):(0|[1-9]\d{0,4})$/.exec(type);
  return decimal && +decimal[1] <= 10000 && +decimal[2] <= +decimal[1];
}

function validSpec(spec) {
  exactFields(spec, ['type'], ['unit','columns']);
  if (Object.hasOwn(spec,'unit') && (typeof spec.unit !== 'string' || !spec.unit.trim())) return false;
  if (spec.type !== 'MEMBERS') return !Object.hasOwn(spec,'columns') && scalar(spec.type);
  const cols = spec.columns;
  return Array.isArray(cols) && cols.length > 0 && cols.length <= 64 &&
    new Set(cols.map(c => identity(c.name))).size === cols.length &&
    cols.every(c => {
      exactFields(c,['name','type']);
      return scalar(c.type);
    });
}

// 投影只接收当前空间、对象已核权的目标。配置仅持有身份与映射，不保存连接信息。
export function available(ctx, target) {
  if (target.spaceId !== ctx.spaceId || target.objectId !== ctx.objectId || target.authorized !== true)
    return false;
  try {
    identity(target.id);
    revision(target.bindingRevision);
    if (!target.fields || Array.isArray(target.fields)) return false;
    const fields = Object.entries(target.fields);
    return ['POINT','HTTP'].includes(target.kind) && fields.length > 0 && fields.length <= 64 &&
      fields.every(([name,spec]) => identity(name) && validSpec(spec));
  } catch { return false; }
}

export function configure(source, target, ruleVersion) {
  const fields = Object.entries(target.fields).map(([name,spec]) => ({
    name, spec, source:source.fields.some(f => f.path === name) ? name : ''
  }));
  return {sourceNode:source.nodeId, sourcePort:source.portId, structure:source.structure,
    ruleVersion, target:target.id, bindingRevision:target.bindingRevision,
    kind:target.kind, fields, publish:'EVERY_RESULT'};
}

export function changePolicy(config, publish) {
  const {compare, periodMillis, repeat, ...base} = config;
  if (publish === 'PERIODIC') return {...base, publish, periodMillis:5000, repeat:true};
  if (publish === 'ON_CHANGE') return {...base, publish, compare:[]};
  return {...base, publish};
}

function checkConfig(config, source, target, ctx, issues) {
  exactFields(config, ['sourceNode','sourcePort','ruleVersion','structure','target','bindingRevision',
    'kind','fields','publish'], ['compare','periodMillis','repeat','publication']);
  identity(config.ruleVersion);
  if (config.ruleVersion !== ctx.ruleVersion || config.bindingRevision !== target.bindingRevision ||
      config.kind !== target.kind) issues.push('版本或目标绑定已变，请重新选择目标。');
  if (config.sourceNode !== source.nodeId || config.sourcePort !== source.portId ||
      config.structure !== source.structure) issues.push('输入来源或结构已变化，请重新选择目标。');

  const {fields, publish, compare, periodMillis} = config;
  const names = new Set(fields.map(f => f.name));
  if (names.size !== fields.length || names.size !== Object.keys(target.fields).length ||
      Object.keys(target.fields).some(name => !names.has(name)))
    issues.push('目标必填字段已变化，请重新选择目标。');

  const used = new Set();
  let arrays = 0;
  for (const field of fields) {
    exactFields(field, ['name','source','spec'],config.publication ? ['role'] : []);
    const {name, spec} = field;
    identity(name);
    if (!field.source) {
      issues.push(name + ' 是必填项，请映射上游字段。');
      continue;
    }
    identity(field.source);
    const matches = source.fields.filter(f => f.path === field.source);
    if (matches.length !== 1 || used.has(field.source)) {
      issues.push(name + ' 的来源缺失或重复。');
      continue;
    }
    used.add(field.source);
    const upstream = matches[0];
    const actual = {type:upstream.type, ...(upstream.unit && {unit:upstream.unit}),
      ...(upstream.columns && {columns:upstream.columns})};
    if (!Object.hasOwn(target.fields,name) || canonicalWireValue(spec) !== canonicalWireValue(target.fields[name])
        || canonicalWireValue(actual) !== canonicalWireValue(spec))
      issues.push(name + ' 类型、单位或成员列不匹配。');
    if (spec.type === 'MEMBERS') arrays++;
  }

  if (target.kind === 'POINT') {
    if (fields.length !== 1 || source.structure === 'COLLECTION' || arrays)
      issues.push('虚拟点只能映射一个标量。');
    if (publish !== 'EVERY_RESULT') issues.push('虚拟点必须逐次更新。');
  }
  if (arrays !== (source.structure === 'COLLECTION' ? 1 : 0)) issues.push('集合需要映射一个成员数组。');
  if (arrays && (target.acceptsMembers !== true ||
      ![target.maxMembers,target.maxBytes,target.minIntervalMillis].every(positive)))
    issues.push('目标未声明数组能力或缺少人数、字节、频率限制。');
  if (publish === 'PERIODIC' && periodMillis < target.minIntervalMillis)
    issues.push('周期短于目标的最小间隔。');
  if (!Object.hasOwn(policies,publish)) issues.push('未知发布策略。');
  if (publish === 'ON_CHANGE' ? !Array.isArray(compare) || !compare.length ||
      new Set(compare).size !== compare.length || compare.some(key => !names.has(key))
    : Object.hasOwn(config,'compare')) issues.push('请仅在按变化时选择已映射的比较字段。');
  if (publish === 'PERIODIC' ? !positive(periodMillis) ||
      (Object.hasOwn(config,'repeat') && typeof config.repeat !== 'boolean')
    : Object.hasOwn(config,'periodMillis') || Object.hasOwn(config,'repeat'))
    issues.push('仅按周期可设置正整数毫秒与重发开关。');
}

function inspect(ctx, node, targets) {
  const {graph,analysis} = ctx;
  const issues = [];
  const edges = graph.edges.filter(e => e.to.nodeId === node.nodeId);
  const edge = edges.length === 1 && edges[0].to.portId === 'result' ? edges[0] : null;
  const fields = edge && ctx.analysisCurrent !== false
    ? upstreamFields(graph,analysis,node.nodeId).filter(f => !metadata.has(f.path)) : [];
  const port = analysis?.nodes?.find(n => n.nodeId === edge?.from.nodeId)?.ports
    .find(p => p.portId === edge.from.portId && p.direction === 'OUTPUT');
  const kinds = port?.guidance?.kinds ?? [];
  const source = {nodeId:edge?.from.nodeId, portId:edge?.from.portId,publicationProfiles:port?.publicationProfiles,
    structure:kinds.length === 1 ? kinds[0] : null, fields};
  if (!fields.length || !['INPUT','ROW','COLLECTION'].includes(source.structure))
    issues.push('请连接一条已解析的结果流，核对端口和字段。');

  let config, target, scope, profile, staleSource = false;
  const intent = Object.hasOwn(ctx.intents??{},node.nodeId) ? ctx.intents[node.nodeId] : null;
  try {
    config = configForPage(node.configJson);
    target = targets.find(t => t.id === config.target);
    if (!target) issues.push(config.target ? '原目标不可用或授权已撤回，请核对业务对象并重新选择。'
      : '请选择当前对象的已授权目标。');
    else {
      if (target.kind === 'POINT' && target.candidates) {
        scope = pointScope(target,intent);
        issues.push(...scope.issues);
      }
      checkConfig(config,source,target,ctx,issues);
      try {
        profile = publicationProfile(source,node,target);
      } catch {
        issues.push('目标发布能力缺失、修订不符或字段已变，请重新解析。');
      }
      checkPublication(config,profile,issues);
      const references = ctx.references?.[node.nodeId];
      staleSource = references?.some(ref => !fields.some(f => f.path === ref.path && sourceKey(f) === ref.key)) ?? false;
      if (profile && config.publication && config.fields.some(f => f.source && f.role !== profile.roles[f.source]))
        staleSource = true;
      if (staleSource)
        issues.push('上游包、代次或字段声明已变，请重新核对映射。');
    }
  } catch {
    config = null;
    issues.push('配置格式无效，请核对节点 JSON 或重新选择目标。');
  }
  const {spaceId,graphId,revision:graphRevision} = ctx;
  return {node, source, config, target, intent, scope, profile, issues, staleSource,
    graph:{spaceId,graphId,graphRevision}};
}

// 规则级阻断与逐目标问题共用一次检查。同一上游不能对同一目标重复登记，实际点也不能跨分支多写。
export function reviewOutputs(ctx) {
  const counts = new Map();
  for (const target of ctx.targets) counts.set(target.id,(counts.get(target.id) ?? 0) + 1);
  const targets = ctx.targets.filter(t => available(ctx,t) && counts.get(t.id) === 1)
    .map(t => t.kind === 'POINT' ? verifyPointChoices(ctx.directory,t) : t);
  const rows = ctx.graph.nodes.filter(n => n.operatorType === operatorType).map(n => inspect(ctx,n,targets));
  const owners = new Map();
  for (const row of rows) {
    const {source,target,scope} = row;
    if (!target) continue;
    const keys = target.kind === 'HTTP' ? [['HTTP',source.nodeId,source.portId,target.id]]
      : scope ? target.candidates.filter(c => !scope.excluded.includes(c.assetId))
        .map(c => ['POINT',c.assetId,c.businessPointId ?? target.id]) : [['POINT',target.objectId,target.id]];
    for (const key of keys) {
      const id = JSON.stringify(key);
      const prior = owners.get(id);
      if (prior) {
        for (const conflict of [row,prior]) {
          if (!conflict.issues.includes('重复写入同一目标。')) conflict.issues.push('重复写入同一目标。');
        }
      } else owners.set(id,row);
    }
  }
  return {rows, targets, blocked:rows.some(row => row.issues.length)};
}

// 宿主持有草稿及撤销历史。快捷建点属于草稿意图，不能混入精确包配置。
export function draftPatch(ctx, row, config, intent) {
  const binding = {...row.node, graphId:ctx.graphId, revision:ctx.revision};
  const profile = config.publication && row.profile;
  // 角色属于目标映射。保持画布公共引用键不变，防止相同单位的完整量与已确认量互换。
  const fields = profile ? config.fields.map(({role,...field}) => ({
    ...field,...(Object.hasOwn(profile.roles,field.source) && {role:profile.roles[field.source]})
  })) : config.fields;
  const sources = config.fields.flatMap(field => row.source.fields.filter(s => s.path === field.source)
    .map(s => ({name:field.name,path:s.path,key:sourceKey(s)})));
  return {binding, configJson:canonicalWireValue({...config,fields}), intent, sources};
}
