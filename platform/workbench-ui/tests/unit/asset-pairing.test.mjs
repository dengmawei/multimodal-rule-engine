import test from 'node:test';
import assert from 'node:assert/strict';
import {treeRows,verifyGraph,verifyInstance,verifyPlan} from '../../src/assets/directory-tree.js';
import {commitBindings,preflight,reconcile} from '../../src/assets/binding-list.js';
import {bindingConfirmed,directory,pointChoices} from '../../src/assets/model.js';
import {loadSample} from '../../src/assets/load-sample.js';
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
  const copy=upgrade(data,'pump',spec,['P061','P062']);
  assert.equal(copy.assets[1].points[0].binding,binding);
  assert.equal(copy.assets[0].revision,'9007199254740994');
  assert.equal(copy.assets[1].points[1].binding,null);
  assert.equal(data.assets[0].points.length,1);
  const conflict=structuredClone(data);
  conflict.assets[1].points.push({...spec,templatePointId:null,businessPointId:'extension'});
  assert.throws(()=>upgrade(conflict,'pump',spec,['P061','P062']),/P062/);
  const partial=upgrade(conflict,'pump',spec,['P061']);
  assert.deepEqual(partial.assets.map(a=>a.assetId),['P061']);
  assert.equal(partial.template.revision,'2');
  assert.equal(conflict.templates[0].revision,'1');
  assert.equal(conflict.assets[1].points[0].binding.bindingRevision,'8');
  for(const ids of [[],['P061','P061'],['unknown']])
    assert.throws(()=>upgrade(data,'pump',spec,ids),/有效实例/);
  conflict.assets[1].points[1].businessPointId='P061.power';
  assert.throws(()=>upgrade(conflict,'pump',spec,['P061']),/P061/);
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

test('单点换绑核对修订、完整流和字段路径',()=>{
  const before={...binding,bindingRevision:'9007199254740993'};
  const next={...binding,bindingRevision:'9007199254740994'};
  assert.ok(bindingConfirmed(before,next,binding));
  assert.equal(bindingConfirmed(before,before,binding),false);
  assert.equal(bindingConfirmed(null,next,binding),false);
  assert.equal(bindingConfirmed(before,{...next,stream:{...stream,parserRevision:'3'}},binding),false);
  assert.equal(bindingConfirmed(before,{...next,fieldPath:'properties.pin'},binding),false);
});

test('U01 三种分母分别计算，额定功率与生产归属从相同基线独立变化',()=>{
  const original=loadSample('base');
  assert.deepEqual(original.pumps.map(p=>p.percent),[80,50,80]);
  assert.deepEqual(original.groups.map(g=>g.percent),[65,80]);
  assert.deepEqual([original.pumpMean,original.groupMean,original.totalRatio.toFixed(2)],[70,72.5,'65.37']);
  const rating=loadSample('rating');
  assert.deepEqual([rating.pumps[0].percent,rating.groups[0].percent],[75,62.5]);
  const transfer=loadSample('transfer');
  assert.deepEqual(transfer.groups.map(g=>g.members),[['P101'],['P102','P103']]);
  assert.deepEqual(transfer.groups.map(g=>g.percent),[80,65]);
  assert.equal(transfer.pumpMean,70);
  assert.deepEqual(loadSample('base'),original);
});

test('同一模板两代实例按实际继承修订定位，缺少版本或新版少点一律拒绝',()=>{
  const mixed=structuredClone(data);
  const extra={...point,templatePointId:'pump.inlet',pointCode:'inlet'};
  mixed.templates[0].revision='2';
  mixed.templates[0].points.push(extra);
  mixed.assets[0].points.push({...extra,businessPointId:'bp61in'});
  mixed.inheritedRevisions={P061:'2',P062:'1'};
  mixed.versions=[{templateId:'pump',revision:'1',pointCount:1},{templateId:'pump',revision:'2',pointCount:2}];
  assert.deepEqual(pointChoices(directory(mixed,'plant-a')).map(p=>p.data.templateRevision),['2','2','1']);
  assert.throws(()=>upgrade(mixed,'pump',{...point,pointCode:'v',templatePointId:'pump.v'},['P062']));
  mixed.inheritedRevisions.P062='2';
  assert.throws(()=>directory(mixed,'plant-a'));
  delete mixed.inheritedRevisions.P062;
  assert.throws(()=>directory(mixed,'plant-a'));
});

test('五项中仅允许服务和浏览器一致的动作与字段，拒绝错行和少行',()=>{
  const body={fieldPath:input.fieldPath};
  const items=Array.from({length:5},(_,i)=>({body,line:i+2,reason:''}));
  const checks=items.map(({line})=>({line,code:'ADD',...body}));
  checks[1].fieldPath='properties.other';
  checks[2].code='REPLACE';
  checks[3].code='SOURCE_OCCUPIED';
  checks[4].code='ASSET_REVISION_CONFLICT';
  const result=reconcile(items,checks);
  assert.deepEqual(result.filter(r=>!r.reason).map(r=>r.line),[2]);
  assert.equal(result[3].reason,'采集点已占用');
  assert.throws(()=>reconcile(items,checks.slice(1)));
  assert.throws(()=>reconcile(items,checks.reverse()));
});

test('同一成员可以在多个组出现，错误目录修订、树环和漏计成员不可展示',()=>{
  const groups=[{groupId:'A',members:['P061']},{groupId:'B',members:['P061','P062']}];
  const relations=[{kind:'TREE',parent:'A',role:'unit',target:'B'}];
  const d={...data,groups,directoryRevision:'55'};
  const graph={directoryRevision:'55',relations,scope:{direct:['P061'],subtree:['P061','P062'],linked:['P061','P062']}};
  assert.equal(verifyGraph(d,groups[0],graph),graph);
  assert.deepEqual(treeRows(groups,d.assets,relations).map(r=>r.id),['A','P061','B','P061','P062']);
  assert.throws(()=>treeRows(groups,d.assets,[...relations,{kind:'TREE',parent:'B',target:'A'}]));
  assert.throws(()=>verifyGraph(d,groups[0],{...graph,directoryRevision:'56'}));
  assert.throws(()=>verifyGraph(d,groups[0],{...graph,scope:{...graph.scope,linked:[]}}));
});

test('升级预检与回读复核继承、绑定修订、来源和既有静态属性',()=>{
  const d={...data,inheritedRevisions:{P062:'1'},attributes:{P062:{rating:'75'}}};
  const body={id:'P062',expectedRevision:'1',templateRevision:'2',points:[]};
  const result={id:'P062',revision:'2',fromTemplate:'1',toTemplate:'2',added:[],retainedBindings:['bp62out'],
    pendingAttributes:[],affectedGroups:[]};
  verifyPlan(d,'upgrades',body,result);
  assert.throws(()=>verifyPlan(d,'upgrades',body,{...result,retainedBindings:[]}));
  const fresh=structuredClone(d);
  fresh.assets[1].revision='2';
  fresh.inheritedRevisions.P062='2';
  verifyInstance(d,fresh,body,result);
  const next=fresh.assets[1].points[0].binding;
  next.bindingRevision='9';
  assert.throws(()=>verifyInstance(d,fresh,body,result));
  next.bindingRevision='8';
  next.stream.parserRevision='3';
  assert.throws(()=>verifyInstance(d,fresh,body,result));
  next.stream.parserRevision='2';
  fresh.attributes.P062={};
  assert.throws(()=>verifyInstance(d,fresh,body,result));
});
