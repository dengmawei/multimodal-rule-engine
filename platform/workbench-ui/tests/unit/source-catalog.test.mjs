import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {compareVersion, csvSnapshot, mappingPlan, parseCatalogJson, readSnapshot} from '../../src/acquisition/source-catalog.js';
import {registeredRows} from '../../src/acquisition/catalog-sync.js';
import {pointFields} from '../../src/acquisition/stream.js';

const file = name => readFileSync('../contract-json/src/test/resources/source-catalog/v1/'+name,'utf8');
const pages = [1,2,3].map(n => JSON.parse(file('hybrid/page-'+n+'.json')));
const local = JSON.parse(file('local/stream.json'));
const hybrid = JSON.parse(file('hybrid/stream.json'));
const csv = file('local/catalog.csv');
const read = (values = pages, ref = hybrid.ref) => {
  let index = 0;
  return readSnapshot(ref, () => values[index++]);
};

test('双来源 D001.inlet 独立匹配，重复文件零增量，缺项保留', async () => {
  const a = csvSnapshot(local.ref,csv), b = await read();
  const rows = a.rows.map(row => ({...row,acquisitionPointId:row.deviceId+'-'+row.pointCode}));
  assert.equal(a.rows[0].fieldPath,'properties.inlet');
  assert.equal(b.rows[0].fieldPath,'properties.p_in');
  assert.throws(() => mappingPlan(local,rows,b),/SOURCE_MISMATCH/);
  assert.throws(() => compareVersion(a,b),/SOURCE_MISMATCH/);
  assert.equal(mappingPlan(hybrid,[],b).batch.length,3);
  assert.equal(compareVersion(a,csvSnapshot(local.ref,csv)),'同版重读');
  assert.equal(mappingPlan(local,rows,a).batch.length,0);
  const empty = await read([{...pages[0],snapshotVersion:'8',totalPoints:0,items:[]}]);
  assert.equal(mappingPlan(hybrid,b.rows,empty).rows.filter(r => r.state==='本地保留').length,6);
});

test('CSV 引号、BOM、跨来源、跨版、重复路径和点码、缺列与空文件', () => {
  const quoted = '\uFEFF'+csv.replaceAll('本地泵 1','"A,""B"""');
  assert.equal(csvSnapshot(local.ref,quoted).rows[0].deviceName,'A,"B"');
  assert.throws(() => csvSnapshot(hybrid.ref,csv),/SOURCE_MISMATCH/);
  assert.throws(() => csvSnapshot(local.ref,csv.replace(',3,',',4,')),/SNAPSHOT_CHANGED/);
  for (const invalid of ['',csv.split('\n')[0],csv.replace('1,plant','1,,plant'),
    csv.replace('properties.inlet','properties.outlet'),csv.replace(',inlet,',',outlet,'),
    csv.replace('本地泵 1','泵 A'),csv.replace('本地泵 1','"未闭合')]) {
    assert.throws(() => csvSnapshot(local.ref,invalid));
  }
});

test('重复页重取原页，首版固定，503 限次，缺页和同版异页整批拒绝', async () => {
  const [a,b,c] = pages;
  const requests = [], values = [a,a,b,c];
  const complete = await readSnapshot(hybrid.ref,(page,version) => {
    requests.push([page,version]);
    return values.shift();
  });
  assert.equal(complete.rows.length,6);
  assert.deepEqual(requests,[[1,undefined],[2,'7'],[2,'7'],[3,'7']]);
  let attempts = 0;
  await assert.rejects(readSnapshot(hybrid.ref,() => {
    attempts++;
    throw Object.assign(new Error('unavailable'),{status:503,code:'SOURCE_UNAVAILABLE'});
  }),/unavailable/);
  assert.equal(attempts,2);
  for (const input of [[b],[a,c],[a,a,a],[a,b,{...c,items:[]}],[a,{...b,snapshotVersion:'8'}],
    [a,{...b,pageSize:3}],[a,{...b,totalPoints:5}],[a,{...a,items:b.items}],
    [a,{...b,items:a.items},c],[{...a,source:local.ref}],[{...a,extra:null}]]) {
    await assert.rejects(read(input));
  }
  assert.throws(() => parseCatalogJson('{"items":[{"a":2,"\\u0061":1}]}'));
});

test('版本按十进制比较，拒绝旧版迟到、同版改名和换序', async () => {
  const current = await read();
  const newer = {...current,version:'9007199254740993'};
  assert.equal(compareVersion(current,newer),'新版');
  assert.throws(() => compareVersion(newer,{...current,version:'9007199254740992'}),/STALE_VERSION/);
  assert.throws(() => compareVersion(current,{...current,rows:current.rows.toReversed()}),/VERSION_CONFLICT/);
  const changed = structuredClone(current);
  changed.rows[0].pointName = '其他压力';
  assert.throws(() => compareVersion(current,changed),/VERSION_CONFLICT/);
});

test('设备字段不全、类型单位或路径变化时禁止整批登记', async () => {
  const candidate = await read();
  for (const diff of [{type:'INT32'},{unit:'kPa'},{fieldPath:'properties.other'},{pointCode:'other'}]) {
    const changed = structuredClone(candidate);
    Object.assign(changed.rows[0],diff);
    assert.match(mappingPlan(hybrid,[],changed).blocked,/声明/);
  }
  candidate.rows.pop();
  assert.match(mappingPlan(hybrid,[],candidate).blocked,/缺少/);
});

test('本地分页冲突、续读失效及授权拒绝均不能按未登记处理', async () => {
  const fields = pointFields(local.fields);
  const first = {fields,rows:[{deviceId:'D1',acquisitionPointId:'a'}],nextAfter:'D1'};
  const second = {fields,rows:[{deviceId:'D2',acquisitionPointId:'b'}],nextAfter:null};
  const missing = () => { throw {status:404,code:'STREAM_NOT_FOUND'}; };
  assert.deepEqual(await registeredRows({catalog:missing},local),[]);
  await assert.rejects(registeredRows({catalog:() => { throw {status:403}; }},local));
  for (const next of [() => first, missing, () => ({...second,fields:fields.toReversed()})]) {
    await assert.rejects(registeredRows({catalog:(_,after) => after ? next() : first},local));
  }
  assert.equal((await registeredRows({catalog:(_,after) => after ? second : first},local)).length,2);
});
