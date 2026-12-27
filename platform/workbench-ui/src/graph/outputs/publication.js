import {exactFields,identity,revision} from '../../preview/wire-values.js';

export const stages = {UPDATE:'有效更新', FINAL:'仅定稿', SNAPSHOT_AND_FINAL:'过程快照与定稿'};
export const roles = {VALUE:'实时值', COMPLETE:'完整量', CONFIRMED:'已确认量', STATUS:'完整程度', DETAIL:'说明'};
export const confirmations = {PROJECTION:'点投影修订', ATTEMPT:'原尝试回执', WRITE:'仅确认写入'};
export const retentionLabels = {ALL:'逐份保留',LATEST:'仅最新',UNTIL_EXPIRY:'按有效期'};

// 计划提供源端口可用的目标能力，目录单独决定可见范围。旧包未声明时保留原配置，
// 不从字段名、目标名或客户端保存的选项推断能力，也不把新键发送给旧包。
export function publicationProfile(source,node,target) {
  const profiles = source.publicationProfiles;
  if (profiles === undefined) return null;
  if (!Array.isArray(profiles) || profiles.length > 256) throw Error('PROFILE_INVALID');
  const matches = profiles.filter(p => p.target === target.id && p.packageDigest === node.packageDigest &&
    p.catalogGeneration === node.catalogGeneration);
  if (matches.length !== 1) throw Error('PROFILE_MISSING');
  const [profile] = matches;
  exactFields(profile,['target','bindingRevision','packageDigest','catalogGeneration','usage','periodicResult',
    'roles','confirmation','allowLatest','allowBatch'],['expiryMillis']);
  const {usage,periodicResult,roles:fields,confirmation,allowLatest,allowBatch} = profile;
  if (profile.bindingRevision !== target.bindingRevision || !['DISPLAY','METER','ALARM','GENERAL'].includes(usage)
      || ![periodicResult,allowLatest,allowBatch].every(v => typeof v === 'boolean')
      || (Object.hasOwn(profile,'expiryMillis') && (!Number.isSafeInteger(profile.expiryMillis) || profile.expiryMillis<=0))
      || (target.kind === 'POINT' ? confirmation !== 'PROJECTION' : !['ATTEMPT','WRITE'].includes(confirmation))
      || !fields || typeof fields !== 'object' || Array.isArray(fields)
      || !Object.keys(fields).length || Object.keys(fields).length > 64) throw Error('PROFILE_INVALID');
  for (const [path,role] of Object.entries(fields)) {
    if (!source.fields.some(f => f.path === path) || typeof role !== 'string' || !Object.hasOwn(roles,role)
        || (!periodicResult && ['COMPLETE','CONFIRMED','STATUS'].includes(role))) throw Error('ROLE_INVALID');
  }
  return profile;
}

export function defaultPublication(profile) {
  return {stage:profile.periodicResult ? 'FINAL' : 'UPDATE', retention:'ALL', mode:'SINGLE',
    confirmation:profile.confirmation};
}

export function canReplace(profile,kind) {
  return kind === 'HTTP' && profile.usage === 'DISPLAY' && profile.allowLatest;
}

export function canExpire(profile,kind) {
  return kind === 'HTTP' && ['DISPLAY','GENERAL'].includes(profile.usage) && !!profile.expiryMillis;
}

export function checkPublication(config,profile,issues) {
  if (!profile) {
    if (Object.hasOwn(config,'publication')) issues.push('当前包未提供发布能力，不能沿用原口径。');
    return;
  }
  if (!Object.hasOwn(config,'publication')) {
    issues.push('旧修订尚未确认发布口径，请核对后启用。');
    return;
  }
  exactFields(config.publication,['stage','retention','mode','confirmation'],['expiryMillis']);
  const {stage,retention,mode,confirmation} = config.publication;
  if (profile.periodicResult ? !['FINAL','SNAPSHOT_AND_FINAL'].includes(stage) : stage !== 'UPDATE')
    issues.push('发布阶段与上游结果不匹配。');
  for (const {name,source} of config.fields) {
    if (!source) continue;
    if (!Object.hasOwn(profile.roles,source)) issues.push(name+' 超出目标允许的发布字段。');
    if (profile.roles[source] === 'COMPLETE' && stage !== 'FINAL')
      issues.push(name+' 绑定完整量，只允许完整定稿。');
  }
  if (retention === 'UNTIL_EXPIRY') {
    if (!canExpire(profile,config.kind) || config.publication.expiryMillis !== profile.expiryMillis)
      issues.push('有效期未获授权或已变化，请重新确认保留策略。');
  } else {
    if (Object.hasOwn(config.publication,'expiryMillis')) issues.push('当前策略不能设置有效期。');
    if (retention !== 'ALL' && !(retention === 'LATEST' && canReplace(profile,config.kind)))
      issues.push('仅支持覆盖的展示目标能选择只保留最新值。');
  }
  if (mode !== 'SINGLE' && !(mode === 'BATCH' && config.kind === 'HTTP' && profile.allowBatch))
    issues.push('当前目标不支持此发送方式。');
  if (confirmation !== profile.confirmation) issues.push('确认层级已变化，请重新核对目标。');
  if (['METER','ALARM'].includes(profile.usage) && config.publish !== 'EVERY_RESULT')
    issues.push('计量与告警应逐份保留，请选择每次发布。');
}

// 试算只读取同一周期的递增修订。定稿封闭该周期，晚到的旧过程也不能恢复已失效值。
// 过程快照和定稿是同一业务结果的不同阶段，定稿时即使数值未变也要重新比较。
export function periodGate(config,profile) {
  const history = new Map();
  let latestEnd = -Infinity;
  const complete = config.fields.some(f => profile.roles[f.source] === 'COMPLETE');
  return event => {
    const {resultKey,resultRevision,startMillis,endMillis,stage,completeness} = event;
    let version;
    try {
      identity(resultKey);
      version = revision(resultRevision);
      if (!Number.isSafeInteger(startMillis) || !Number.isSafeInteger(endMillis) || endMillis <= startMillis)
        throw Error('PERIOD_INVALID');
      if (!['SNAPSHOT','FINAL'].includes(stage) || !['VERIFIED','PARTIAL','UNAVAILABLE','AS_RECEIVED'].includes(completeness))
        throw Error('STATE_INVALID');
    } catch {
      return {invalid:'周期身份、修订或状态不明'};
    }
    const prior = history.get(resultKey);
    if (prior && (prior.startMillis !== startMillis || prior.endMillis !== endMillis))
      return {invalid:'周期边界已变化'};
    if (prior && (prior.final || version <= prior.version)) return {ignore:true};
    history.set(resultKey,{startMillis,endMillis,version,final:stage === 'FINAL'});
    // 晚到的历史定稿可形成逐份责任，但不能替换最新值、点投影或周期缓存。
    const historical = endMillis < latestEnd;
    latestEnd = Math.max(latestEnd,endMillis);
    if (historical && (config.kind === 'POINT' || config.publish === 'PERIODIC')) return {ignore:true};
    const period = {resultKey,resultRevision,startMillis,endMillis,stage,completeness};
    if (config.fields.some(f => profile.roles[f.source] === 'STATUS' && event.values?.[f.source] !== completeness))
      return {period,historical,invalid:'状态字段与本期完整程度不一致'};
    if (complete && (stage !== 'FINAL' || completeness !== 'VERIFIED'))
      return {period,historical,invalid:'本期无完整定稿，完整量不可用'};
    if (stage !== 'FINAL' && config.publication.stage === 'FINAL')
      return {period,historical,invalid:'等待本期定稿'};
    if (completeness === 'UNAVAILABLE' && config.fields.some(f => profile.roles[f.source] !== 'STATUS'
        && profile.roles[f.source] !== 'DETAIL')) return {period,historical,invalid:'本期无可用量'};
    return {period,historical};
  };
}
