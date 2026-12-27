import {periodGate} from './publication.js';

// 只接收离线脱敏的上游结果，按提交顺序逐目标独立重放。窗口从零开始，时钟单位为毫秒。
// 样本中的 outputId 是位置别名，模拟报文不构造正式写点、交付身份或回执。
export function previewOutput(row, sample) {
  const messages = [], skipped = [];
  const {config, target} = row;
  if (!sample || !Array.isArray(sample.results) || row.scope || row.issues.length || sample.objectId !== target.objectId ||
      sample.sourceNode !== config.sourceNode || sample.sourcePort !== config.sourcePort) return null;
  // 新口径使用指定图修订和绑定的结果样本。换版、改绑后不可沿用旧目标的预计数量。
  if (row.profile || sample.graph) {
    const pin = sample.graph;
    if (!Array.isArray(sample.bindings) || sample.bindings.length > 32) return null;
    const bindings = sample.bindings.filter(item => item?.nodeId === row.node.nodeId);
    if (bindings.length !== 1) return null;
    const [binding] = bindings;
    if (!pin || pin.spaceId !== row.graph.spaceId || pin.graphId !== row.graph.graphId ||
        pin.graphRevision !== row.graph.graphRevision || sample.ruleVersion !== config.ruleVersion ||
        binding.target !== config.target || binding.bindingRevision !== config.bindingRevision) return null;
  }
  const {fields,publish,periodMillis} = config;
  const periodic = publish === 'PERIODIC';
  if (!Number.isSafeInteger(sample.end) || sample.end < 0 || sample.results.length > 1000 ||
      sample.results.some((e,i) => !e || !Number.isSafeInteger(e.at) || e.at < 0 || !e.outputId ||
        (i && e.at < sample.results[i-1].at) || (e.values && !e.eventTime)) ||
      (periodic && sample.end / periodMillis > 10000))
    return {messages,unavailable:true,skipped:['无法估算，请核对样本顺序、窗口和间隔。']};

  const gate = row.profile?.periodicResult ? periodGate(config,row.profile) : null;
  let latest, compared, fresh = false, lastSent = -Infinity, currentPeriod, historical = false;
  function invalidate(time, reason) {
    latest = compared = undefined;
    fresh = false;
    if (currentPeriod && !historical) currentPeriod.reason = reason;
    skipped.push(time + ' ms · ' + reason);
  }
  function send(time) {
    if (!latest || (periodic && config.repeat === false && !fresh)) return;
    const body = periodic ? {...latest, plannedAt:time} : latest;
    // 外发报文的限额不能丢弃同一提交中的虚拟点更新。同值新位置仍保留原时间。
    if (target.kind==='HTTP') {
      if (new TextEncoder().encode(JSON.stringify(body)).length > target.maxBytes)
        return invalidate(time,'报文超限，整份跳过');
      if (time - lastSent < target.minIntervalMillis) return invalidate(time,'目标频率超限');
    }
    messages.push(body);
    lastSent = time;
    fresh = false;
  }

  let tick = periodic ? periodMillis : Infinity;
  function advance(until) {
    while (tick <= until) {
      send(tick);
      tick += periodMillis;
    }
  }
  const seen = new Set();
  for (const event of sample.results) {
    const {at,outputId,values} = event;
    if (at > sample.end) break;
    if (seen.has(outputId)) continue;
    seen.add(outputId);
    // 同刻先触发已经到期的计划，不用后来提交的结果回填。
    advance(at);
    const decision = gate?.(event);
    if (decision?.ignore) continue;
    const period = decision?.period;
    historical = !!decision?.historical;
    if (gate && !historical) currentPeriod = {period,reason:decision.invalid,fields:undefined};
    if (decision?.invalid) {
      invalidate(at,decision.invalid);
      continue;
    }
    if (!values || fields.some(f => !Object.hasOwn(values,f.source) || values[f.source] == null)) {
      invalidate(at,'必填值不可用');
      continue;
    }
    if (fields.some(f => f.spec.type === 'MEMBERS' &&
        (!Array.isArray(values[f.source]) || values[f.source].length > target.maxMembers))) {
      invalidate(at,'成员无效或超限，整份跳过');
      continue;
    }
    const mapped = Object.fromEntries(fields.map(f => [f.name,values[f.source]]));
    if (period && !historical) currentPeriod.fields = mapped;
    if (publish === 'ON_CHANGE') {
      const key = JSON.stringify([period?.resultKey,period?.stage,period?.completeness,...config.compare.map(name => mapped[name])]);
      if (key === compared) continue;
      compared = key;
    }
    latest = {objectId:sample.objectId,outputId,eventTime:event.eventTime,...(period && {period}),
      fields:mapped,units:Object.fromEntries(fields.filter(f => f.spec.unit).map(f => [f.name,f.spec.unit]))};
    fresh = true;
    if (!periodic) send(at);
  }
  advance(sample.end);
  return {messages,skipped,currentPeriod};
}
