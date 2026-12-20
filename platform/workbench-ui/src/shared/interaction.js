/** 只接收调用方归一化的展示状态。缺失或未识别的监控状态不能推断为正常。 */
const states = new Map([
  ['NORMAL', ['正常', 'normal']],
  ['WAITING', ['等待中', 'pending']],
  ['FAILED', ['失败', 'error']],
  ['REJECTED', ['已拒绝', 'error']],
  ['UNKNOWN', ['状态未知', 'pending']],
  ['STALE', ['已过期', 'pending']],
  ['SUBMITTING', ['正在提交', 'pending']],
  ['UNCONFIRMED', ['结果待核实', 'pending']],
  ['VERIFYING', ['正在查证', 'pending']],
  ['CONFIRMED', ['已确认', 'normal']]
]);

export function displayState(state) {
  const [label, tone] = states.get(state) ?? states.get('UNKNOWN');
  return {label, tone};
}

export function displayValue(value) {
  return value == null || value === '' ? '未提供' : String(value);
}

export function readFailure(error) {
  return [401, 403].includes(error?.status) || ['FORBIDDEN', 'UNAUTHENTICATED'].includes(error?.code)
    ? 'DENIED' : 'FAILED';
}

export function sameObject(item, other) {
  return !!item && !!other && item.id === other.id && item.revision === other.revision;
}

/** 只按调用方提供的根因关联折叠，不按错误码猜测因果。缺少关联的提示逐条保留。 */
export function diagnosticGroups(rows) {
  const byCause = new Map();
  const roots = new Set(rows.map(row => row.rootId).filter(Boolean));
  for (const row of rows) {
    const key = row.rootId || (roots.has(row.id) ? row.id : Symbol());
    if (!byCause.has(key)) byCause.set(key, []);
    byCause.get(key).push(row);
  }
  return Array.from(byCause.values(), group => {
    const root = group.find(row => row.rootId)?.rootId;
    const primary = group.find(row => row.id === root) ?? group[0];
    return {primary, impacts:group.filter(row => row !== primary)};
  });
}
