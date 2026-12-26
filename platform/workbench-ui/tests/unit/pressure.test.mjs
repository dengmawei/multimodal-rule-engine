import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {examples, pressureStream, trial} from '../../src/acquisition/pressure.js';
import {observation, statusOf} from '../../src/acquisition/observation.js';
import {previewLayout} from '../../src/acquisition/layout-preview.js';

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

for (const mode of ['single','multi']) {
  const fixture = name => readFileSync(new URL(
    '../../../contract-json/src/test/resources/source-catalog/v2/'+mode+'/'+name,import.meta.url),'utf8').trim();
  const stream = JSON.parse(fixture('stream.json'));
  const rawJson = fixture('message.json');
  const pointer = mode === 'single' ? '/value' : '/data/p_out';
  test(mode+' · v2 逐项核对声明、点码、毫秒时间和原文路径，失败不返回部分压力', () => {
    assert.equal(examples[mode].json,rawJson);
    assert.deepEqual(pressureStream(mode,'plant-a',examples[mode].instance),stream);
    const result = trial(mode,rawJson);
    assert.deepEqual(result.values.map(v=>[v.path,v.literal]),mode === 'single' ?
      [['/value','0.40']] : [['/data/p_in','0.50'],['/data/p_out','1.38']]);
    assert.equal(trial(mode,fixture('missing.json')).error,'解析失败 · '+pointer);
    const other = mode === 'single' ? 'multi' : 'single';
    for (const invalid of [rawJson.slice(0,-1), examples[other].json,
      rawJson.replace('1767225600000','9223372036854775808'),rawJson.replace(/0\.[45]0/,'"0.40"'),
      rawJson.replace('"time":','"t\\u0069me":1,"time":'),rawJson.replace(/0\.[45]0/,'null')]) {
      assert.ok(trial(mode,invalid).error);
      assert.equal(trial(mode,invalid).values,undefined);
    }
    if (mode==='single') assert.match(trial(mode,rawJson.replace('inlet','outlet')).error,/\/point/);
    const extra = trial(mode,rawJson.replace('{','{"note":"hidden",'));
    assert.equal(extra.rawJson,'');
    assert.equal(extra.values.length,stream.fields.length);
  });
  test(mode+' · 只读预览校验回执，拒绝异源、修订错配、矛盾数值和半条结果', () => {
    const origin = {topic:'pressure',sourceInstanceId:stream.ref.sourceInstanceId,partitions:[1]};
    const settings = {stream,partition:1,start:'100',limit:1};
    const source = {stream:stream.ref,partition:1,position:'100'};
    const readings = stream.fields.map((field,i)=>({field,source,deviceId:'D001',timestampMillis:'1767225600000',
      value:{kind:'float64',data:{value:mode==='single'?'0.4':i?'1.38':'0.5'}}}));
    function preview(change) {
      const row = structuredClone({partition:1,position:'100',rawJson,readings,pointer:null});
      const response = {stream:structuredClone(stream),samples:[row]};
      change?.(row,response);
      const client = {call:(path,method,body)=>{
        assert.equal(path,'/acquisition/preview');
        assert.equal(method,'POST');
        assert.deepEqual(body,{topic:'pressure',stream,partition:1,position:'100',limit:1});
        return response;
      },checked:(value,inspect)=>inspect(value)};
      return previewLayout({client,space:'plant-a',base:'/acquisition'},origin,settings);
    }
    assert.equal(preview()[0].rawJson,rawJson);
    for (const change of [row=>row.readings.pop(),row=>row.pointer=pointer,row=>row.position='99',
      row=>row.readings[0].source.stream.sourceInstanceId='other',row=>row.readings[0].value.data.value='5.0',
      (_,response)=>response.stream.layout.devicePointer='/other']) {
      assert.throws(()=>preview(change),/RESPONSE_INVALID/);
    }
    const [failed] = preview(row=>Object.assign(row,{rawJson:fixture('missing.json'),readings:[],pointer}));
    assert.equal(failed.error,'解析失败 · '+pointer);
    assert.equal(failed.values,null);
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

test('备份提交独立于重试与冲突，关闭或未来提交不得冒充已确认', () => {
  const source = {spaceId:'plant-a',sourceInstanceId:examples.local.instance};
  const read = (state, committedAtMillis) => observation({...source,observation:{formatVersion:1, source,
    backup:{state,observedAtMillis:'110',validUntilMillis:'180',committedAtMillis}}},null,115).backup;
  assert.equal(statusOf(read('RETRYING','100'),115),'备份重试中');
  assert.equal(statusOf(read('CONFLICT','100'),115),'原文冲突 · 已停止');
  assert.equal(read('ENABLED','100').committed,100);
  assert.equal(read('DISABLED','100'),null);
  assert.equal(read('ENABLED','111'),null);
});
