import test from 'node:test';
import assert from 'node:assert/strict';
import {commitBindings,preflight} from '../../src/assets/binding-list.js';
import {directory,pointChoices} from '../../src/assets/model.js';
import {scopeCounts,upgrade} from '../../src/assets/tree.js';

const stream={spaceId:'plant-a',sourceInstanceId:'local',streamId:'pressure',streamRevision:'1',parserRevision:'2'};
const point={templatePointId:'pump.outlet',pointCode:'outlet',name:'出口压力',type:'FLOAT64',unit:'MPa'};
const input={deviceId:'D061',pointCode:'outlet',acquisitionPointId:'cp61out',fieldPath:'properties.p_out',type:'FLOAT64',unit:'MPa'};
const binding={deviceId:input.deviceId,acquisitionPointId:input.acquisitionPointId,fieldPath:input.fieldPath,stream,bindingRevision:'8'};
const row={...stream,deviceId:'D061',pointCode:'outlet',acquisitionPointId:'cp61out',
  assetId:'P061',assetRevision:'9007199254740993',businessPointId:'bp61out'};
const data=directory({spaceId:'plant-a',writable:true,groups:[],
  templates:[{templateId:'pump',revision:'1',points:[point]}],
  assets:[{assetId:'P061',revision:row.assetRevision,templateId:'pump',points:[{...point,businessPointId:'bp61out'}]},
    {assetId:'P062',revision:'1',templateId:'pump',points:[{...point,businessPointId:'bp62out',binding}]}]},'plant-a');
const catalog={catalog:async()=>({rows:[input],nextAfter:null})};
const active=()=>true;
const hybrid={...row,sourceInstanceId:'hybrid'};

test('按来源隔离同设备点码，已占用与跨源可选分开，过时修订和错设备禁止写入',async()=>{
  for(const [record,reason] of [[row,'采集点已占用'],[hybrid,''],[{...hybrid,deviceId:'D062'},'一级映射不符'],
    [{...hybrid,assetRevision:'2'},'实例修订已过时']]){
    const [item]=await preflight(data,[record],catalog,active);
    assert.equal(item.reason,reason);
    assert.equal(item.body.fieldPath,'properties.p_out');
  }
  await assert.rejects(preflight(data,[{...row,spaceId:'other'}],catalog,active));
});

test('一份流分页一次读全，重复、断页和离开页面不产生可选清单',async()=>{
  const calls=[];
  const api={catalog:async(ref,cursor)=>{
    calls.push(cursor);
    return cursor ? {rows:[input],nextAfter:null} : {rows:[],nextAfter:'D060'};
  }};
  const list=await preflight(data,[hybrid,hybrid],api,active);
  assert.deepEqual(calls,[null,'D060']);
  assert.ok(list.every(item=>item.reason==='业务点重复'));
  await assert.rejects(commitBindings({},list,active,()=>{}));
  await assert.rejects(preflight(data,[row],{catalog:async()=>({rows:[],nextAfter:'D060'})},active));
  await assert.rejects(preflight(data,[row],api,()=>false));
});

test('回执后仍须核实同一业务点绑定修订，修订未推进拒绝成功',async()=>{
  const selected=await preflight(data,[hybrid],catalog,active);
  const fresh=structuredClone(data);
  fresh.assets[0].revision='9007199254740994';
  const api={change:async()=>({revision:fresh.assets[0].revision}),read:async()=>fresh};
  await assert.rejects(commitBindings(api,selected,active,()=>{}));
  const p=fresh.assets[0].points[0];
  p.binding={...selected[0].body,bindingRevision:'2'};
  await assert.rejects(commitBindings(api,selected,active,()=>{}));
  p.binding.bindingRevision='1';
  assert.equal(await commitBindings(api,selected,active,()=>{}),fresh);
});

test('升级按模板整批保留绑定，扩展冲突拒绝，不改变单点引用',()=>{
  const spec={...point,templatePointId:'power',pointCode:'power',unit:'kW',name:'功率'};
  const copy=upgrade(data,'pump',spec);
  assert.equal(copy.assets[1].points[0].binding,binding);
  assert.equal(copy.assets[0].revision,'9007199254740994');
  assert.equal(copy.assets[1].points[1].binding,null);
  assert.equal(data.assets[0].points.length,1);
  const conflict=structuredClone(data);
  conflict.assets[1].points.push({...spec,templatePointId:null,businessPointId:'extension'});
  assert.throws(()=>upgrade(conflict,'pump',spec),/P062/);
  const [missing,chosen]=pointChoices(data);
  assert.ok(missing.disabled);
  assert.deepEqual(chosen.data,{spaceId:'plant-a',assetId:'P062',assetRevision:'1',templateId:'pump',
    templateRevision:'1',templatePointId:'pump.outlet',businessPointId:'bp62out',pointCode:'outlet',type:'FLOAT64',unit:'MPa',binding});
  chosen.data.binding.stream.streamRevision='10';
  assert.equal(stream.streamRevision,'1');
});

test('U01 下级交叠和双向关系都去重，只计一跳',()=>{
  assert.deepEqual(scopeCounts(['a'],[{members:['a','b']},{members:['b','c']}],
    new Map([['a',['b','d']],['b',['a','d']],['d',['e']]])),[1,3,4]);
});
