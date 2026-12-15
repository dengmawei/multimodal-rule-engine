export const debugKinds = {
  DATA:'业务样本', WATERMARK:'水位线', INPUT_IDLE:'分片空闲', INPUT_RESUME:'分片恢复', INPUT_END:'结束分片',
  ADVANCE_PROCESSING_TIME:'推进处理时间', RELEASE_MOCK_RESPONSE:'释放模拟响应',
};
export const sourceStep = kind => ['DATA','WATERMARK','INPUT_IDLE','INPUT_RESUME','INPUT_END'].includes(kind);

function integer(value, label) {
  if (!/^-?(0|[1-9]\d*)$/.test(String(value)) || !Number.isSafeInteger(Number(value))) {
    throw new Error(label + '须为可精确表示的整数。');
  }
  return Number(value);
}
function jsonText(text, label) {
  try { JSON.parse(text); } catch { throw new Error(label + '的 JSON 无效。'); }
  return text;
}

/** 保留输入事件和带类型的断言值原文，避免重编码时舍入十进制数据或大整数。 */
export function buildFixture(fields, steps, assertions) {
  const partitions = fields.partitions.trim().split(/[\s,，]+/).filter(Boolean);
  if (!partitions.length) throw new Error('请填写至少一个来源分片。');
  const rangeStartMillis = integer(fields.start,'范围起点');
  const rangeEndMillis = integer(fields.end,'范围终点');
  if (rangeStartMillis >= rangeEndMillis) throw new Error('范围终点须晚于起点。');
  const resultLimit = integer(fields.limit,'捕获明细上限');
  if (resultLimit < 1 || resultLimit > 100) throw new Error('捕获明细上限须为 1 至 100。');
  return {
    partitions, rangeStartMillis, rangeEndMillis,
    initialClockMillis:fields.clock === '' ? null : integer(fields.clock,'初始处理时间'),
    steps:steps.map(step => ({
      id:step.id.trim(),kind:step.kind,partition:sourceStep(step.kind) ? step.partition.trim() : null,
      event:step.kind === 'DATA' ? jsonText(step.event,'样本') : null,
      millis:['WATERMARK','ADVANCE_PROCESSING_TIME'].includes(step.kind) ? integer(step.millis,'步骤时间') : null,
      afterData:!sourceStep(step.kind) && step.afterData ? step.afterData.trim() : null,
      mockArea:step.kind === 'RELEASE_MOCK_RESPONSE' ? step.mockArea : null,
    })),
    expected:assertions.map(row => ({recordKind:row.recordKind.trim(),entity:row.entity.trim(),field:row.field.trim(),
      taggedValue:jsonText(row.taggedValue,'期望字段值'),occurrences:integer(row.occurrences,'期望次数')})),
    resultLimit,
  };
}
