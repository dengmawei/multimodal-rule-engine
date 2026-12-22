import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {examples, pressureStream, trial} from '../../src/acquisition/pressure.js';
import {observation, statusOf} from '../../src/acquisition/observation.js';

for (const mode of ['local','hybrid']) {
  const fixture = name => readFileSync(new URL(
    '../../../contract-json/src/test/resources/source-catalog/v1/'+mode+'/'+name,import.meta.url),'utf8');
  const stream = JSON.parse(fixture('stream.json'));
  const json = fixture('message.json').trim();
  test(mode+' · 按来源声明顺序读压力，保留原始小数位', () => {
    assert.equal(examples[mode].json,json);
    assert.deepEqual(pressureStream(mode,'plant-a',examples[mode].instance),stream);
    const result = trial(mode,json);
    assert.equal(result.deviceId,'D001');
    assert.equal(result.timestamp,'1767225600000');
    assert.deepEqual(result.values.map(v=>[v.pointCode,v.literal,v.unit]),
      mode==='local' ? [['inlet','0.40','MPa'],['outlet','1.10','MPa']] :
        [['inlet','0.50','MPa'],['outlet','1.38','MPa']]);
    assert.equal(trial(mode,json.replace('0.50','0.40')).values[0].literal,'0.40');
  });
  test(mode+' · 损坏、类型错误、重复键与跨布局输入不能产生部分结果', () => {
    for (const raw of [JSON.parse(fixture('records.jsonl').split('\n')[3]).payload,
      json.replace(/0\.[45]0/,'"0.40"'),json.replace('{"','{"deviceId":"D999","'),
      json.replace('{"','{"device\\u0049d":"D002","'),json.replace(/0\.[45]0/,'null'),
      examples[mode==='local'?'hybrid':'local'].json]) {
      assert.ok(trial(mode,raw).error);
      assert.equal(trial(mode,raw).values,undefined);
    }
  });
}

test('接收与备份各自过期，迟到、缺报、跨空间及实例重建不得延续正常状态', () => {
  const source = {spaceId:'plant-a',sourceInstanceId:examples.local.instance};
  const reception = {state:'RECEIVING',observedAtMillis:'100',validUntilMillis:'120'};
  const backup = {state:'DISABLED',observedAtMillis:'110',validUntilMillis:'180'};
  const value = {...source,observation:{formatVersion:1,source,reception,backup}};
  const initial = observation(value,null,110);
  assert.equal(statusOf(initial.reception,119),'接收中');
  assert.equal(statusOf(initial.reception,120),'停更 · 未知');
  assert.equal(statusOf(initial.backup,120),'已关闭');
  assert.equal(statusOf(initial.backup,180),'停更 · 未知');
  for (const invalid of [null, {...reception,state:'NORMAL'}, {...reception,observedAtMillis:'99'},
    {...reception,observedAtMillis:'130'}, {...reception,validUntilMillis:'NaN'}]) {
    const next = observation({...source,observation:{...value.observation,reception:invalid}},initial,115);
    assert.equal(next.reception.at,100);
    assert.equal(statusOf(next.reception,115),'观测中断 · 未知');
    assert.equal(statusOf(next.backup,115),'已关闭');
  }
  for (const change of [{spaceId:'plant-b'},{sourceInstanceId:examples.hybrid.instance}]) {
    const next = observation({...value,...change},initial,120);
    assert.equal(next.reception,null);
    assert.equal(next.backup,null);
  }
});
