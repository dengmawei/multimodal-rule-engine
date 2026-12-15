import {identity} from '../preview/wire-values.js';

export const waitLabels = {
  PLAN: '等待固定执行计划',
  SOURCE_REGISTRATION: '等待接入登记来源分片',
  EXECUTION_GATE: '等待运行门允许执行',
  SOURCE_WATERMARK: '等待来源水位线',
  INPUT: '等待数据或来源进度',
  RECOVERY_CONFIRMATION: '等待恢复确认（R）',
  WATERMARK_SETTLEMENT: '正在结算水位线',
  WINDOW_WATERMARK: '等待水位线关闭开放窗口',
  CAPTURE: '等待结果捕获',
  CAPTURE_QUOTA: '捕获额度已满，待捕获结果仍保留',
  FINISH: '输入与计算已结算，等待收尾',
  RELEASING: '等待 Worker 和包引用释放',
  TERMINAL: '终态已记录',
  RELEASE_UNPROVEN: '计算与交付已结算，旧 Worker 的释放尚未确认',
  DETAIL_UNAVAILABLE: '帧明细暂不可用',
};

export const phaseLabels = {ACCEPTED:'启动已接纳', PREPARING:'准备中', PREPARED:'已准备',
  ABORTING:'取消中', ABORTED:'已取消', STOPPING:'收尾中', STOPPED:'已停止', COMPLETED:'已完成',
  FINISHED_HELD:'已结算 · 待释放证明'};
export const targetLabels = {PENDING:'待派发', UNKNOWN:'目标确认未知', TARGET_OBSERVED:'已查到目标效果，确认待保护',
  ACKNOWLEDGED:'目标确认已保护'};
export const discardLabels = {BAD_QUALITY:'坏质量', LATE:'迟到', OUTSIDE_ANALYSIS_RANGE:'超出分析范围'};

/** 背压使用服务端裁决。旧响应或缺少证据时保留未知。 */
export function sourcePressureLabel(retention) {
  if (retention?.backpressured === false) return '来源未报告保管背压';
  if (retention?.backpressured !== true) return '来源保管状态未知';
  if (retention.reason === 'TIME_INPUT_RETENTION_QUOTA') return '来源保管额度已满，暂不接纳新位置';
  return '来源背压 · 原因待确认';
}

export function timestamp(value) {
  if (value == null || !/^-?\d+$/.test(String(value))) return '未知';
  const safe = BigInt(value);
  if (safe < -8640000000000000n || safe > 8640000000000000n) return String(value) + ' ms';
  return new Date(Number(safe)).toISOString().replace('T', ' ').replace('Z', ' UTC');
}

export function qualityLabel(flags) {
  if (!Array.isArray(flags) || flags.length === 0) return '未授权或未知';
  if (flags.includes('PARTIAL_TIME_RANGE')) return '部分窗口 · 有效数据仅覆盖本次分析范围';
  if (flags.includes('GOOD')) return '完整窗口';
  return flags.join('、');
}

function resultTimestamp(cell) {
  if (!cell?.data || !/^-?\d+$/.test(cell.data.epochSeconds)) return null;
  return timestamp(BigInt(cell.data.epochSeconds) * 1000n + BigInt(cell.data.nanoAdjustment || 0) / 1000000n);
}

function duration(value) {
  if (!/^\d+$/.test(String(value))) return value;
  const millis = BigInt(value);
  const remainder = (millis % 1000n).toString().padStart(3, '0').replace(/0+$/, '');
  return String(millis / 1000n) + (remainder ? '.' + remainder : '') + ' s';
}

const percent = new Intl.NumberFormat('zh-CN', {style:'percent', maximumFractionDigits:6});
function ratio(value) {
  return /^(?:0(?:\.\d+)?|1(?:\.0+)?)$/.test(String(value)) ? percent.format(Number(value)) : value;
}

const displayQuality = {GOOD:'完整', PARTIAL:'部分覆盖', UNKNOWN:'未知',
  SYNTHETIC:'含合成数据', UNAVAILABLE:'不可用'};
const gridUnavailable = {MEMBER_MISSING:'成员缺失', SYNTHETIC_MEMBER_DISALLOWED:'当前配置不接收合成成员'};
const missing = '未授权或未知';

/** 只读取后端已投影的字段。业务明确给出的空值与未投影字段分别提示。 */
export function captureResult(effect) {
  try {
    const value = JSON.parse(effect.eventPayload).value;
    const fields = value.payload?.data?.values ?? {};
    const field = name => fields[name]?.data?.value;
    const at = name => resultTimestamp(fields[name]);
    const selected = name => fields[name]?.kind === 'null' ? '未知' : field(name) ?? missing;
    const flags = Array.isArray(value.quality?.flags) ? value.quality.flags : [];
    const base = {
      entity: value.entityKey?.data?.value ?? selected('groupId'),
      start: at('start'), end: at('end'), publication: resultTimestamp(value.eventTime),
      quality: flags.length ? flags.map(flag => displayQuality[flag] ?? flag).join('、') : missing,
    };
    const details = definitions => definitions.map(([label, name, format]) => [
      label, format ? format(selected(name)) : selected(name),
    ]);
    const horizon = extra => [...extra, ['已覆盖至', at('closedThrough') ?? missing]];
    const kind = value.recordKind ?? (['count','avg','nominalEnd'].some(name => name in fields) ? 'temperature-window' : null);
    switch (kind) {
      case 'periodModeReport':
        return {...base, title:'工况时长汇总', details:details([
          ['周期','periodId'], ['待机','idleMillis',duration], ['运行','runningMillis',duration],
          ['故障','faultMillis',duration], ['未知','unknownMillis',duration], ['有效时长','validMillis',duration],
          ['总时长','totalMillis',duration], ['有效占比','validRatio',ratio], ['运行占比','runningRatio',ratio],
        ]), coverage:at('closedThrough')};
      case 'periodQuantityReport': {
        const measures = details([
          ['周期','periodId'], ['已知用量','knownQuantity'], ['总用量','totalQuantity'],
          ['单位','unit'], ['未知时长','unknownMillis',duration],
        ]);
        // 报告范围外和范围内已登记的未知时段分别展示，以服务端投影为准。
        const outside = field('outsideReportMillis');
        if (fields.outsideReportMillis?.kind === 'int64' && /^[1-9]\d*$/.test(String(outside))) {
          measures.push(['报告范围外时长', duration(outside)]);
        }
        return {...base, title:'班次用量汇总', details:horizon(measures)};
      }
      case 'grid-temperature-metric': {
        const gridDetails = details([
          ['平均温度（℃）','meanTemperature'], ['合成成员','syntheticMembers'],
          ['预期成员','expectedMembers'],
        ]);
        // 契约以显式 null 表示结果可用。比例只能由已授权的两个成员计数计算。
        if (fields.unavailableReason?.kind === 'null') {
          const synthetic = field('syntheticMembers');
          const expected = field('expectedMembers');
          if (Number.isSafeInteger(synthetic) && Number.isSafeInteger(expected)
              && expected > 0 && synthetic >= 0 && synthetic <= expected) {
            gridDetails.push(['合成比例', percent.format(synthetic / expected)]);
          }
        } else {
          gridDetails.push(...details([
            ['不可用原因','unavailableReason', reason => gridUnavailable[reason] ?? reason],
          ]));
        }
        return {...base, title:'机组对齐指标', start:at('gridTime'), details:gridDetails};
      }
      case 'temperature-alarm': {
        const transition = {TRIGGERED:'触发', RECOVERED:'恢复'};
        return {...base, title:'机组温度告警', start:at('effectiveTime'), details:details([
          ['告警动作','transition', state => transition[state] ?? state], ['告警实例','episodeId'],
        ])};
      }
      case 'temperature-window':
        return {...base, title:'温度窗口统计', quality:qualityLabel(flags),
          nominalEnd:flags.includes('PARTIAL_TIME_RANGE') ? at('nominalEnd') : null,
          details:details([['计数','count'], ['合计','sum'], ['最小','min'], ['最大','max'], ['均值','avg']])};
      default:
        return {...base, title:'其他计算结果', details:[]};
    }
  } catch {
    return {entity:missing, title:'结果字段不可读', quality:missing, details:[]};
  }
}

export class TimeRunApi {
  constructor(client, space) {
    this.client = client;
    this.base = '/api/control/spaces/' + identity(space) + '/sample-starts';
  }
  observation(operation) {return this.client.call(this.base + '/observations/' + identity(operation) + '/time');}
  results(operation, limit) {
    if (!Number.isInteger(limit) || limit < 1 || limit > 256) throw new TypeError('TIME_EXECUTION_RESULT_LIMIT');
    return this.client.call(this.base + '/results/' + identity(operation) + '/time/' + limit);
  }
  delivery(operation) {return this.client.call(this.base + '/results/' + identity(operation) + '/time/delivery');}
  deliveryEffect(operation, effect) {
    return this.client.call(this.base + '/results/' + identity(operation) + '/time/delivery/' + identity(effect));
  }
  start(command) {return this.client.call(this.base, 'POST', command);}
  request(request) {return this.client.call(this.base + '/' + identity(request));}
  finish(request) {
    return this.client.call(this.base + '/' + identity(request) + '/time-input/execution/finish', 'POST');
  }
}

const blank = () => ({operation: null, progress: null, results: null, delivery: null, projected: 'EMPTY',
  resultError: null, deliveryState: 'WAITING', error: null, loading: false});
const errorCode = error => error?.code ?? 'RESULT_UNKNOWN';
const denied = error => [401,403,404].includes(error?.status);

/** 只显示当前操作的最新响应。失联保留有时间戳的只读快照并显式标记。 */
export class TimeRunMonitor {
  constructor(api, onChange) {
    this.api = api;
    this.onChange = onChange;
    this.state = blank();
    this.sequence = 0;
  }
  publish(values) {
    this.state = {...this.state, ...values};
    this.onChange(this.state);
  }
  clear() {
    this.sequence += 1;
    this.publish(blank());
  }
  async load(operation, limit = 20) {
    operation = identity(operation);
    const ticket = ++this.sequence;
    if (operation !== this.state.operation) this.publish({...blank(), operation});
    this.publish({loading: true, error: null});

    try {
      const progress = await this.api.observation(operation);
      if (ticket !== this.sequence) return;
      if (progress.run.operationId !== operation) throw new Error('TIME_OBSERVATION_IDENTITY_MISMATCH');
      const runScope = progress.run.runScope;
      this.publish({progress, projected: 'CURRENT', results: null, delivery: null, resultError: null, deliveryState: 'LOADING'});
      // 捕获与外部交付独立查询。先取得的捕获列表不等候目标应答。
      await Promise.all([this.readResults(operation, limit, runScope, ticket), this.readDelivery(operation, runScope, ticket)]);
    } catch (error) {
      if (ticket !== this.sequence) return;
      if (denied(error)) this.publish({...blank(), operation, projected: 'UNKNOWN', error: errorCode(error)});
      else this.publish({projected: this.state.progress ? 'STALE' : 'UNKNOWN', error: errorCode(error)});
    } finally {
      if (ticket === this.sequence) this.publish({loading: false});
    }
  }

  async readResults(operation, limit, scope, ticket) {
    try {
      const results = await this.api.results(operation, limit);
      if (ticket !== this.sequence) return;
      if (results?.runScope !== scope) {
        this.publish({resultError: 'RESULT_IDENTITY_MISMATCH'});
        return;
      }
      this.publish({results});
    } catch (error) {
      if (ticket === this.sequence) this.publish({resultError: errorCode(error)});
    }
  }

  async readDelivery(operation, scope, ticket) {
    try {
      const delivery = await this.api.delivery(operation);
      if (ticket !== this.sequence) return;
      if (!delivery || (delivery.runScope != null && delivery.runScope !== scope)) {
        this.publish({deliveryState: 'ERROR'});
      } else if (delivery.targetId === null) {
        this.publish({deliveryState: 'UNBOUND'});
      } else {
        identity(delivery.targetId);
        this.publish({delivery, deliveryState: 'BOUND'});
      }
    } catch {
      if (ticket === this.sequence) this.publish({deliveryState: 'ERROR'});
    }
  }
}
