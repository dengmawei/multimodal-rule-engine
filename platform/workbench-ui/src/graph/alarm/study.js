import {horizon, readings, pumpEvents} from './samples.js';

export const defaults = Object.freeze({
  version:1, triggerSeconds:60, recoverySeconds:30, recovery:'independent',
  scope:'U01', identity:'source', distinct:'device'
});

// 编辑器只持有样本参数。未知版本保留原文，不能套用新版默认值后覆盖。
export function validStudy(value) {
  const seconds = n => Number.isSafeInteger(n) && n >= 0 && Number.isSafeInteger(n * 1000);
  return value?.version === 1 && Object.keys(value).length === Object.keys(defaults).length
    && seconds(value.triggerSeconds) && seconds(value.recoverySeconds)
    && ['independent','false'].includes(value.recovery)
    && ['U01','D1','D2'].includes(value.scope)
    && ['source','device'].includes(value.identity)
    && ['device','group'].includes(value.distinct);
}

// 每次只回放一个对象。有效区间支撑到边界的到期动作先于同刻下一条输入。
// 未知、冲突或成员更换中止候选，已开启的实例只在明确满足恢复条件时关闭。
/** @param {Array<{at:number,temperature:number|null,conflict?:boolean,membersChanged?:boolean}>} samples */
export function timeline(config, samples = readings, end = horizon) {
  if (!validStudy(config)) throw new Error('INVALID_ALARM_STUDY');
  const rows = [], events = [], spans = [];
  let episode = null, start = null, temperature = null, highSeconds = 0;
  let due = null, previous = 0;
  const record = (at, reason, event = null) =>
    rows.push({at, temperature, reason, active:episode, event});
  function commit() {
    const opening = episode === null;
    const at = due;
    if (opening) {
      episode = 'A' + (spans.length + 1);
      start = at;
    }
    const event = {at, episodeId:episode, eventId:'E' + (events.length + 1),
      transition:opening ? 'TRIGGERED' : 'RECOVERED'};
    events.push(event);
    if (!opening) {
      spans.push({start, end:at, closed:true});
      episode = null;
    }
    due = null;
    record(at, opening ? '触发' : '恢复', event);
  }
  function advance(at) {
    if (at < previous || at > end) throw new Error('INVALID_SAMPLE_TIME');
    if (temperature > 85) highSeconds += at - previous;
    if (due !== null && due <= at) commit();
    previous = at;
  }
  for (const input of samples) {
    const {at} = input;
    advance(at);
    temperature = input.temperature;
    const action = episode ? '恢复' : '触发';
    const blocked = input.conflict ? '条件冲突' : !Number.isFinite(temperature) ? '缺测，判断未知' : '';
    const qualifies = episode
      ? temperature <= (config.recovery === 'independent' ? 80 : 85)
      : temperature > 85;
    if (input.membersChanged && due !== null) {
      due = null;
      record(at, '成员变化，取消' + action + '计时');
    }
    if (blocked || !qualifies) {
      const reason = blocked || (episode ? '未达恢复条件' : '未达触发条件');
      record(at, reason + (due !== null ? '，取消' + action + '计时' : ''));
      due = null;
    } else if (due === null) {
      due = at + (episode ? config.recoverySeconds : config.triggerSeconds);
      if (due === at) commit();
      else record(at, '开始' + action + '计时');
    } else record(at, '延续' + action + '计时');
  }
  advance(end);
  if (episode) spans.push({start, end, closed:false});
  return {rows, events, spans, highSeconds, active:episode, due,
    openSeconds:spans.reduce((sum, span) => sum + span.end - span.start, 0)};
}

// 先核对完整身份及载荷，再筛选、按生效时间分窗。目标回执不参与业务计数。
// 仅本样本具备完整转换及期初 A0，正式边界状态须由告警节点提供。
export function countPumps(config, inputs = pumpEvents) {
  if (!validStudy(config)) throw new Error('INVALID_ALARM_STUDY');
  const seen = new Map();
  const log = inputs.map(event => {
    const {source, eventId, device, group, at, transition, episodeId} = event;
    if (![eventId, source, device, group, episodeId].every(id => typeof id === 'string' && id.trim())
        || !Number.isSafeInteger(at) || at < 0 || at >= 7200
        || !['TRIGGERED','RECOVERED'].includes(transition)) throw new Error('INVALID_EVENT');
    const key = JSON.stringify(config.identity === 'source' ? [source,eventId] : [source,device,eventId]);
    const payload = JSON.stringify([device,group,at,transition,episodeId]);
    const duplicate = seen.has(key);
    if (duplicate && seen.get(key) !== payload) throw new Error('EVENT_ID_CONFLICT');
    seen.set(key,payload);
    return {...event, duplicate};
  }).filter(e => config.scope === e.group || config.scope === e.device).sort((a,b) => a.at - b.at);

  const initial = config.scope === 'D2' ? [] : ['A0'];
  const windows = [[0,3600],[3600,7200],[0,7200]].map(([start,end]) => {
    const active = new Set(initial);
    const objects = new Set();
    let received = 0, triggered = 0, recovered = 0;
    for (const event of log) {
      if (event.at >= end) break;
      if (event.at >= start) received++;
      if (event.duplicate) continue;
      const opening = event.transition === 'TRIGGERED';
      if (opening) active.add(event.episodeId);
      else active.delete(event.episodeId);

      if (event.at < start) continue;
      if (opening) {
        triggered++;
        objects.add(event[config.distinct]);
      } else recovered++;
    }
    return {start,end,received,unique:triggered + recovered,triggered,recovered,
      objects:[...objects],active:[...active]};
  });
  return {windows,log,initial};
}
