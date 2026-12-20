import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {comparison,directory,mismatch,bindingMatches} from '../../src/assets/model.js';
import {AssetApi} from '../../src/api/asset-api.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';

const before = JSON.parse(readFileSync(new URL('../../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json', import.meta.url),'utf8'));
const group = {groupId:'G1',revision:'9007199254740993',members:['P101','P102','P103']};
const result = {before,groupRevision:group.revision,members:group.members,added:['P103'],removed:[],missing:['P103'],bindingChanges:['P103']};
const point = {...before.template,name:'驱动端温度',type:'FLOAT64'};
const row = {...point,fieldPath:'properties.de'};
test('点码、路径、类型与单位分别核对，绑定必须匹配整份来源', () => {
  assert.equal(mismatch(point,row),'');
  assert.match(mismatch(point,{...row,pointCode:'nde'}),/用途/);
  assert.match(mismatch(point,{...row,fieldPath:'properties.nde'}),/用途/);
  assert.match(mismatch(point,{...row,unit:'K'}),/单位/);
  assert.match(mismatch(point,{...row,type:'INT32'}),/类型/);
  const b = {...before.bindings.P101,stream:before.stream.ref};
  assert.ok(bindingMatches(b,b));
  for (const key of Object.keys(b.stream)) assert.ok(!bindingMatches(b,{...b,stream:{...b.stream,[key]:'other'}}));
});
test('只读 R1、候选完整三成员，不接受错版、伪差异或缩减范围', () => {
  const read = value => comparison(value,before.ref,group);
  assert.equal(read(result).before.members.length,2);
  for (const edit of [{members:before.members},{members:[...group.members,'P101']},{added:[]},{removed:['P101']},
    {groupRevision:'9007199254740992'},{missing:['P999']},{bindingChanges:[]},
    {before:{...before,bindings:{}}},{before:{...before,ref:{...before.ref,revision:'2'}}}])
    assert.throws(() => read({...result,...edit}));
});
test('拒绝覆盖继承点、跨空间目录和缺少成员的响应', () => {
  const template = {templateId:'pump',revision:'1',points:[point]};
  const data = {spaceId:'plant-a',templates:[template],assets:[{assetId:'P101',templateId:'pump',revision:'2',
    points:[{...point,businessPointId:'bp101de'}]}],groups:[],writable:false};
  assert.equal(directory(data,'plant-a'),data);
  assert.throws(() => directory(data,'other'));
  assert.throws(() => directory({...data,groups:[{...group,snapshots:[]}]},'plant-a'));
  data.assets[0].points[0].unit = 'K';
  assert.throws(() => directory(data,'plant-a'));
});
test('写入不接受其他对象、其他空间、旧修订的回执', async () => {
  for (const edit of [{spaceId:'wrong'},{id:'P102'},{revision:'1'}]) {
    const client = new WorkbenchApi({origin:'http://localhost',bearer:'a'.repeat(40),
      fetch:async () => Response.json({spaceId:'plant-a',id:'P101',revision:'2',...edit})});
    await assert.rejects(new AssetApi(client,'plant-a').change({kind:'bindings',id:'P101',expectedRevision:'1',body:{}}),/RESPONSE_INVALID/);
  }
});
