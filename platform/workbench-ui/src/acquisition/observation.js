import {check, position} from './stream.js';

const labels = {
  reception:{RECEIVING:'接收中', STOPPED:'已停止', STALE:'停更', FAILED:'接收异常'},
  backup:{ENABLED:'已启用', DISABLED:'已关闭', FAILED:'备份异常', STALE:'停更'}
};

// 接收和备份由不同消费者上报。只有同一空间、物理实例和通道才能延续最后观测时间。
export function observation(value, previous, now) {
  if (!value) return previous && {...previous, unavailable:true};
  const {spaceId, sourceInstanceId, observation: report} = value;
  const same = previous?.spaceId === spaceId && previous?.sourceInstanceId === sourceInstanceId;
  const valid = report?.formatVersion === 1 && report.source?.spaceId === spaceId &&
    report.source?.sourceInstanceId === sourceInstanceId;
  function channel(key) {
    const last = same && previous[key];
    const item = valid && report[key];
    try {
      check(item && typeof item.state === 'string' && Object.hasOwn(labels[key], item.state));
      const at = Number(position(item.observedAtMillis));
      const until = Number(position(item.validUntilMillis));
      check(at <= now && until >= at && until <= 8640000000000000 && (!last || at >= last.at));
      return {at, until, label:labels[key][item.state]};
    } catch {
      return last ? {at:last.at, until:0, label:''} : null;
    }
  }
  return {spaceId, sourceInstanceId, reception:channel('reception'), backup:channel('backup')};
}

export function statusOf(channel, now, unavailable = false) {
  if (!channel) return '未知';
  if (unavailable || !channel.label) return '观测中断 · 未知';
  if (now >= channel.until || channel.label === '停更') return '停更 · 未知';
  return channel.label;
}
