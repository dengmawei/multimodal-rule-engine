import test from 'node:test';
import assert from 'node:assert/strict';
import {TimeRunMonitor, captureResult, timestamp, qualityLabel, sourcePressureLabel} from '../../src/run/time-run.js';

test('refresh failure marks the prior projection stale and prevents old operation responses crossing scope', async () => {
  const waiting = new Map();
  const api = {observation: operation => new Promise((resolve, reject) => waiting.set(operation, {resolve, reject})),
    results: operation => Promise.resolve({runScope: operation, effects: [], totalEffects: 0}),
    delivery: () => Promise.resolve(null)};
  const monitor = new TimeRunMonitor(api, () => {});
  const stale = monitor.load('old');
  const current = monitor.load('new');
  waiting.get('new').resolve({run: {operationId: 'new', runScope: 'new'}});
  await current;
  waiting.get('old').resolve({run: {operationId: 'old', runScope: 'old'}});
  await stale;
  assert.equal(monitor.state.progress.run.operationId, 'new');
  const retry = monitor.load('new');
  waiting.get('new').reject({status: 503});
  await retry;
  assert.equal(monitor.state.projected, 'STALE');
  assert.equal(monitor.state.progress.run.operationId, 'new');
});

test('rendering preserves long milliseconds and explains a partial window', () => {
  assert.equal(timestamp(null), '未知');
  assert.equal(timestamp('9223372036854775807'), '9223372036854775807 ms');
  assert.match(qualityLabel(['PARTIAL_TIME_RANGE']), /分析范围/);
});

test('captured industrial results show their own fields and keep absent evidence unknown', () => {
  const projected = (recordKind, values, flags = ['GOOD']) => ({eventPayload:JSON.stringify({value:{
    recordKind, quality:{flags}, entityKey:{data:{value:'E1'}},
    eventTime:{data:{epochSeconds:'60'}},
    payload:{data:{values:Object.fromEntries(Object.entries(values).map(([name, value]) => [name, {data:{value}}]))}},
  }})});
  const mode = captureResult(projected('periodModeReport', {periodId:'minute', idleMillis:'10000',
    runningMillis:'25000', unknownMillis:'5000', faultMillis:'20000', validMillis:'55000', totalMillis:'60000',
    validRatio:'0.91666667', runningRatio:'0.41666667'}, ['PARTIAL']));
  assert.equal(mode.title, '工况时长汇总');
  assert.equal(mode.quality, '部分覆盖');
  assert.deepEqual(Object.fromEntries(mode.details), {
    周期:'minute', 待机:'10 s', 运行:'25 s', 故障:'20 s', 未知:'5 s', 有效时长:'55 s', 总时长:'60 s',
    有效占比:'91.666667%', 运行占比:'41.666667%',
  });
  const shift = captureResult(projected('periodQuantityReport', {knownQuantity:'25.000000', unknownMillis:'600000'}));
  assert.deepEqual(shift.details.find(([label]) => label === '已知用量'), ['已知用量', '25.000000']);
  assert.deepEqual(shift.details.find(([label]) => label === '未知时长'), ['未知时长', '600 s']);
  const grid = captureResult(projected('grid-temperature-metric',
    {syntheticMembers:'0', unavailableReason:'MEMBER_MISSING'}, ['UNKNOWN']));
  assert.equal(grid.quality, '未知');
  assert.deepEqual(grid.details.find(([label]) => label === '不可用原因'), ['不可用原因', '成员缺失']);
  assert.deepEqual(grid.details.find(([label]) => label === '合成成员'), ['合成成员', '0']);
  const alarm = captureResult(projected('temperature-alarm', {transition:'RECOVERED'}));
  assert.deepEqual(alarm.details[0], ['告警动作', '恢复']);
  const window = captureResult(projected('temperature-window', {count:'1', avg:'81.00'}));
  assert.equal(window.details.find(([label]) => label === '均值')[1], '81.00');
  const unknown = captureResult(projected('future-result', {count:'8'}));
  assert.equal(unknown.title, '其他计算结果');
  assert.deepEqual(unknown.details, []);
  assert.equal(captureResult({eventPayload:'bad-json'}).title, '结果字段不可读');
});

test('shift results distinguish an explicit unknown total, an absent field, and a measured zero', () => {
  const total = values => Object.fromEntries(captureResult({eventPayload:JSON.stringify({value:{
    recordKind:'periodQuantityReport', payload:{data:{values}},
  }})}).details)['总用量'];

  assert.equal(total({totalQuantity:{kind:'null', data:false}}), '未知');
  assert.equal(total({}), '未授权或未知');
  assert.equal(total({totalQuantity:{kind:'decimal', data:{value:'0.000000'}}}), '0.000000');
});

test('shift results display report coverage outside the analysis separately from unknown intervals', () => {
  const millis = value => ({kind:'int64', data:{value}});
  const details = values => Object.fromEntries(captureResult({eventPayload:JSON.stringify({value:{
    recordKind:'periodQuantityReport', payload:{data:{values}},
  }})}).details);

  const first = details({unknownMillis:millis('0'), outsideReportMillis:millis('28200000')});
  assert.equal(first['未知时长'], '0 s');
  assert.equal(first['报告范围外时长'], '28200 s');
  const second = details({unknownMillis:millis('1200000'), outsideReportMillis:millis('0')});
  assert.equal(second['未知时长'], '1200 s');
  assert.equal('报告范围外时长' in second, false);
  assert.equal('报告范围外时长' in details({unknownMillis:millis('0')}), false);
});

test('grid results show the authorized synthetic share only for usable slots and explain unavailable slots', () => {
  const integer = value => ({kind:'int32', data:{value}});
  const explicitNull = {kind:'null', data:false};
  const details = values => Object.fromEntries(captureResult({eventPayload:JSON.stringify({value:{
    recordKind:'grid-temperature-metric', payload:{data:{values}},
  }})}).details);
  const usable = {meanTemperature:{kind:'decimal', data:{value:'16.000000'}},
    expectedMembers:integer(2), unavailableReason:explicitNull};

  const original = details({...usable, syntheticMembers:integer(0)});
  assert.equal(original['合成比例'], '0%');
  assert.equal('不可用原因' in original, false);
  const filled = details({...usable, syntheticMembers:integer(1)});
  assert.equal(filled['合成比例'], '50%');
  assert.equal('不可用原因' in filled, false);

  const unavailable = details({...usable, meanTemperature:explicitNull, syntheticMembers:integer(1),
    unavailableReason:{kind:'text', data:{value:'MEMBER_MISSING'}}});
  assert.equal(unavailable['不可用原因'], '成员缺失');
  assert.equal(unavailable['平均温度（℃）'], '未知');
  assert.equal('合成比例' in unavailable, false);
  assert.equal('合成比例' in details({...usable, syntheticMembers:integer(1), expectedMembers:undefined}), false);
  assert.equal('合成比例' in details({...usable, syntheticMembers:integer(3)}), false);
});

test('source pressure text reflects the server verdict and preserves an unknown state', () => {
  assert.match(sourcePressureLabel({backpressured:true, reason:'TIME_INPUT_RETENTION_QUOTA'}), /保管额度已满/);
  assert.equal(sourcePressureLabel({backpressured:false, retained:17, capacity:17}), '来源未报告保管背压');
  assert.equal(sourcePressureLabel(null), '来源保管状态未知');
  assert.equal(sourcePressureLabel({backpressured:true, reason:'NEW_REASON'}), '来源背压 · 原因待确认');
});

test('a delayed delivery reply leaves results visible and never implies a capture target', async () => {
  let completeDelivery;
  const api = {observation: async () => ({run:{operationId:'runA',runScope:'scopeA'}}),
    results: async () => ({runScope:'scopeA',effects:[],totalEffects:0}),
    delivery: () => new Promise(resolve => {completeDelivery = resolve;})};
  const monitor = new TimeRunMonitor(api, () => {});
  const loading = monitor.load('runA');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(monitor.state.deliveryState, 'LOADING');
  assert.equal(monitor.state.results.totalEffects, 0);
  completeDelivery({targetId:'targetA',pending:0,unknown:1,observed:0,acknowledged:0});
  await loading;
  assert.equal(monitor.state.deliveryState, 'BOUND');
  assert.equal(monitor.state.delivery.unknown, 1);
  api.delivery = async () => ({targetId:null,pending:0,unknown:0,observed:0,acknowledged:0});
  await monitor.load('runA');
  assert.equal(monitor.state.deliveryState, 'UNBOUND');
  api.delivery = async () => {throw {status:503,code:'DELIVERY_UNKNOWN'};};
  await monitor.load('runA');
  assert.equal(monitor.state.deliveryState, 'ERROR');
});
