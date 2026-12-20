import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
import {AcquisitionApi} from '../../src/api/acquisition-api.js';
import {inspectSample} from '../../src/acquisition/sample.js';
import {batchError, pointFields, position, registrationRows, sameStream} from '../../src/acquisition/stream.js';
import {compareBatch, directoryPage, locateRows, pointTarget, targetStream} from '../../src/acquisition/directory.js';
import {readRoute, routeSearch} from '../../src/shell/routes.js';

const path = new URL('../../../build-verification/src/test/resources/', import.meta.url);
const stream = JSON.parse(readFileSync(new URL('point-contracts/v1/stream.json', path),'utf8'));
const ref = stream.ref;
const fields = pointFields(stream.fields);
const rawJson = readFileSync(new URL('group-temperature/v1/readings.jsonl',path),'utf8').split(/\r?\n/)[0];
const readings = readFileSync(new URL('point-contracts/v1/readings.jsonl',path),'utf8').split(/\r?\n/).slice(0,2).map(JSON.parse);
const sample = {rawJson, partition:0, position:'100', readings, pointer:null};
const origin = {topic:'pump', sourceInstanceId:ref.sourceInstanceId, partitions:[0]};
const pageRows = fields.map(({fieldPath,pointCode}) =>
  ({deviceId:'D1',fieldPath,acquisitionPointId:'cp1'+pointCode}));

function apiWith(response, observe = () => {}) {
  const client = new WorkbenchApi({origin:'https://ui.invalid',bearer:'U'.repeat(40),fetch:async (url, options) => {
    observe(url, options);
    return Response.json(response);
  }});
  return new AcquisitionApi(client, ref.spaceId);
}

test('报文原值、长整型时间、位置和拒绝路径不经浮点数重写', () => {
  const max = '9223372036854775807';
  const row = inspectSample({...sample, position:max, rawJson:rawJson.replace('1767225600000',max)},fields);
  assert.equal(row.timestamp,max);
  assert.equal(row.position,max);
  assert.deepEqual(row.values.map(value => value.literal),['10','41']);
  assert.equal(row.error,'');
  for (const bad of ['01','-1','9223372036854775808',1]) assert.throws(() => position(bad));
  const invalid = inspectSample({...sample, rawJson:rawJson.replace('41','"41"')},fields);
  assert.match(invalid.error,/\/properties\/nde/);
  assert.equal(invalid.values[1].literal,'"41"');
  assert.equal(inspectSample({...sample,rawJson:rawJson.replace('41','41,"password":"hidden"')},fields).rawJson,'');
});

test('采样核对服务端拒绝和每个单值的来源、位点、字段声明', async () => {
  const preview = row => apiWith({stream,samples:[row]}).preview(origin,{stream,partition:0,start:'100',limit:2});
  const [result] = await preview(sample);
  assert.equal(result.rawJson,rawJson);
  assert.equal(result.deviceId,'D1');
  const [rejected] = await preview({...sample,pointer:'/properties/de',readings:[]});
  assert.match(rejected.error,/\/properties\/de/);
  for (const change of [
    row => row.readings.pop(),
    row => row.readings[1].source.stream.parserRevision = '4',
    row => row.readings[0].field.unit = 'K',
    row => row.readings[1].source.position = '101',
    row => row.pointer = '/properties/nde'
  ]) {
    const changed = structuredClone(sample);
    change(changed);
    await assert.rejects(preview(changed),/RESPONSE_INVALID/);
  }
});

test('只接收授权来源的公开标识，校验集群与主题实例组合', async () => {
  const value = {topic:'pump',clusterId:'a',topicId:'b',partitions:[1],sourceInstanceId:'kafka.a.b'};
  const result = await apiWith({...value, password:'hidden'}).source('pump');
  assert.deepEqual(result,value);
  await assert.rejects(apiWith({...value,topicId:'c'}).source('pump'),/RESPONSE_INVALID/);
  await assert.rejects(apiWith({topics:['a','user@host']}).topics(),/RESPONSE_INVALID/);
});

test('重投按设备折叠，目录按完整路径核对，重复点号和缺项禁止提交', () => {
  const rows = registrationRows([{deviceId:'D1'},{deviceId:'D1'},{deviceId:'D2'}],fields,pageRows);
  assert.equal(rows.length,2);
  assert.match(batchError(rows),/全部/);
  assert.equal(batchError([rows[0]]),'');
  assert.equal(compareBatch(pageRows,rows).confirmed,false);
  assert.equal(compareBatch(pageRows,[rows[0]]).confirmed,true);
  rows[1].points[0].acquisitionPointId='cp1de';
  assert.match(batchError(rows),/重复/);
  assert.match(compareBatch(pageRows,rows).conflicts[0],/D2 .*D1/);
  assert.throws(() => directoryPage(stream,pageRows.slice(0,1),null,ref));
});

test('只发一个登记请求，响应必须完整对应原批次', async () => {
  const devices = [{deviceId:'D1',points:pageRows.map(({fieldPath,acquisitionPointId}) => ({fieldPath,acquisitionPointId}))}];
  const calls = [];
  await apiWith({stream,devices},(url,options) => calls.push({url,options})).register(origin,stream,devices);
  assert.equal(calls.length,1);
  assert.match(calls[0].url,/\/api\/control\/spaces\/plant-a\/acquisition\/registrations$/);
  assert.deepEqual(JSON.parse(calls[0].options.body),{topic:'pump',stream,devices});
  await assert.rejects(apiWith({stream,devices:[]}).register(origin,stream,devices),/RESPONSE_INVALID/);
});

test('目录拒绝错空间、旧实例和错误修订，按设备翻页定位并中止失效读取', async () => {
  for (const key of Object.keys(ref)) {
    const wrong = {...ref,[key]:'9'};
    assert.equal(sameStream(ref,wrong),false);
    assert.throws(() => directoryPage(stream,pageRows,null,wrong));
  }
  const target = pointTarget(ref,pageRows[0]);
  assert.deepEqual(targetStream(ref.spaceId,target),ref);
  assert.equal(target.point,'cp1de');
  const calls = [];
  const api = {catalog: async (_,cursor) => {
    calls.push(cursor);
    return {rows:cursor ? pageRows : [], nextAfter:cursor ? null : 'D0'};
  }};
  const page = await locateRows(api,ref,list => list.length,() => true);
  assert.deepEqual(page.rows,pageRows);
  assert.deepEqual(calls,[null,'D0']);
  await assert.rejects(locateRows(api,ref,() => false,() => false),/SESSION_ENDED/);
  assert.deepEqual(calls,[null,'D0',null]);
});

test('可直接打开的绑定目标限定空间、来源、流和两种修订，不能以当前版本补缺', () => {
  const target = pointTarget({...ref,parserRevision:'9007199254740993'},pageRows[0]);
  const search = routeSearch(ref.spaceId,'assets',{...target,rawJson,token:'never'});
  assert.deepEqual(readRoute(search),{space:ref.spaceId,view:'assets',...target});
  for (const key of Object.keys(target)) {
    const incomplete = new URLSearchParams(search);
    incomplete.delete(key);
    assert.throws(() => readRoute(incomplete));
  }
  assert.throws(() => readRoute(search + '&point=cp1nde'));
  assert.throws(() => routeSearch(ref.spaceId,'ingress',{...target,streamRevision:'01'}));
});
