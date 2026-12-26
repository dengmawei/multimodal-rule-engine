"""离线核对同一轮接口、封存段和接收端。禁止用跨轮的同名版本代替同一实例。"""
import json
from pathlib import Path
import sys

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent


def read(name):
    return json.loads((root / (name + '.json')).read_text(encoding='utf8'))


def require(value, reason):
    if not value:
        raise ValueError(reason)


def parts(items):
    result = {(p['stageId'], p['partitionId']): p for p in items}
    require(len(items) == len(result) == 12, '重复或缺失分区')
    return result


def cuts(receipt, before, after, p0):
    require(receipt['phase'] == 'CONFIRMED' and receipt['effectiveVersion'] == after['version']
            and receipt['revision'] == after['controlRevision']
            and receipt['version'] == before['version']
            and receipt['controlRevision'] == before['controlRevision']
            and receipt['effectiveOperation'] == before['operationId'] == after['operationId'], '决定身份不符')
    old = parts(before['transfer']['partitions'])
    current = parts(after['transfer']['partitions'])
    sealed = parts([s for s in after['transfer']['segments'] if s['epoch'] == before['ownerEpoch']])
    for key, cut in parts(receipt['partitions']).items():
        expected = {'p0': p0, 'p1': '38'}[key[1]]
        require(cut['nextPosition'] == old[key]['nextPosition'] == sealed[key]['nextPosition']
                == current[key]['startPosition'] == expected, '切点不符 ' + str(key))
        require(cut['frameDigest'] == sealed[key]['frameDigest'] == old[key]['frameDigest'], '封存摘要不符')


switch = read('activate-submit')
require(switch == read('activate-query'), '原请求决定不同')
cuts(switch, read('activate'), read('unknown'), '53')
cuts(read('rollback-submit'), read('rollback'), read('reversed'), '54')
blocked = read('unknown')['transfer']
silent = [p for p in blocked['partitions'] if p.get('stateOnly')]
require(len(silent) == 1 and silent[0]['partitionId'] == 'p0' and silent[0]['lastPosition'] == '53',
        '缺少仅状态提交')
require(len(read('fenced')) == 12 and all(row['code'] == 'EXECUTION_PERMIT_REVOKED'
        for row in read('fenced')), '旧许可未失效')
require([row['confirmed'] for row in read('subscription')] == [1, 2, 3], '下游游标不连续')
require({row['reason'] for row in read('commands') if row['phase'] == 'REJECTED'}
        == {'PREVIOUS_TARGET_UNSETTLED', 'GRAPH_PLAN_CHANGED', 'CONTROL_REVISION_CONFLICT'}, '拒绝原因不符')
notify = read('notify-requests')
archive = read('archive-requests')
require([row['method'] for row in notify] == ['PUT', 'GET', 'PUT', 'PUT', 'PUT']
        and notify[0]['attemptId'] == notify[1]['attemptId'], '原尝试查询不符')
unknown, = [d for s in blocked['segments'] for d in s['deliveries'] if d['state'] == 'UNKNOWN']
require(unknown['attemptId'] == notify[0]['attemptId'], '页面原尝试不符')
settled = read('settled')['transfer']
acks = settled['deliveries'] + [d for s in settled['segments'] for d in s['deliveries']]
writes = [d for d in archive + notify if d['method'] == 'PUT']
require(len(writes) == len({d['effectId'] for d in writes}) == 9, '重复或遗漏外部写入')
require(all(d['state'] == 'ACKNOWLEDGED' for d in acks), '存在未结交付')
require({(d['effectId'], d['attemptId']) for d in acks} == {(d['effectId'], d['attemptId']) for d in writes},
        '交付与接收端不符')
print('PASS — 12 partitions, 2 decisions, 9 effects, 1 lookup, subscription 1/2/3')
