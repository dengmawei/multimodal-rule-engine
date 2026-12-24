import test from 'node:test';
import assert from 'node:assert/strict';
import {directory} from '../../src/assets/model.js';
import {pumps,templates} from '../fixtures/pressure-batch.mjs';
import {pressureGroups,buildScope,settingsFrom,findPeer,createGroups,targetsFor,
  effectivePeriod,checkRepair} from '../../src/graph/batch/pressure-scope.js';
import {compareTemplate,upgradePatch} from '../../src/graph/batch/template-upgrade.js';

test('同一百泵清单先确认 98，补绑且排除直报后新增一台，原消费席位不变',()=>{
  const {data,catalog}=pumps();
  const groups=pressureGroups(directory(data,'plant-a'));
  const settings=settingsFrom();
  const first=buildScope(groups,false,new Set(),settings);
  assert.equal(first.ready.length,98);
  assert.equal(first.allowed,false);
  assert.deepEqual(first.blocked.map(r=>[r.id,r.issue]),[['P061','缺出口'],['P062','直报压差']]);
  const initial=buildScope(groups,false,new Set(['P061','P062']),settings).scope;
  const pump=data.assets[60];
  const body={...catalog.points[1],stream:catalog.stream.ref,businessPointId:'P061.outlet'};
  pump.points[1].binding={...body,bindingRevision:'1'};
  pump.revision='3';
  const command={body,id:'P061',expectedRevision:'2'};
  assert.ok(checkRepair(data,command,{revision:'3'}));
  assert.ok(!checkRepair(data,command,{revision:'4'}));
  const fixed=pressureGroups(data);
  assert.equal(buildScope(fixed,true,new Set(),settings).allowed,false);
  const result=buildScope(fixed,true,new Set(['P062']),settings,initial);
  assert.equal(result.allowed,true);
  assert.deepEqual(result.added,['P061']);
  assert.deepEqual(result.removed,[]);
  assert.equal(result.scope.members.flatMap(m=>m.points).length,198);
  assert.deepEqual(targetsFor(result.scope,'new').map(t=>[t.id,t.members.length]),[['new-G1',60],['new-G2',39]]);
  assert.deepEqual(data.groups.map(g=>g.members.length),[60,40]);
  assert.deepEqual(initial.plans.map(p=>p.members.length),[98]);
});

test('同组不同设备、同码不同来源、角色重用、跨组重复全部拦截',()=>{
  const {data}=pumps();
  const outlet=index=>data.assets[index].points[1].binding;
  outlet(0).deviceId='D002';
  outlet(1).stream={...outlet(1).stream,sourceInstanceId:'foreign'};
  outlet(2).fieldPath='properties.inlet';
  data.groups[1].members.push('P003');
  const check=buildScope(pressureGroups(data),true,new Set(),settingsFrom());
  assert.equal(check.allowed,false);
  assert.deepEqual(check.duplicates,['P003']);
  assert.deepEqual(check.blocked.slice(0,3).map(p=>p.id),['P001','P002','P003']);
});

test('补绑只查同一来源的同一设备，拒绝游标循环、错误单位和回读错点',async()=>{
  const {data,catalog}=pumps();
  const row=pressureGroups(data)[1].rows[0];
  const next={rows:catalog.points.map((p,i)=>({...p,...catalog.stream.fields[i],type:'FLOAT64'})),nextAfter:null};
  const api={catalog:async(ref,after)=>{
    assert.deepEqual(ref,catalog.stream.ref);
    return after?next:{rows:[],nextAfter:'D060'};
  }};
  assert.equal((await findPeer(api,row)).acquisitionPointId,'D061.outlet');
  next.rows[1].unit='Pa';
  await assert.rejects(findPeer(api,row),/PEER_NOT_FOUND/);
  await assert.rejects(findPeer({catalog:async()=>({rows:[],nextAfter:'D001'})},row),/PEER_NOT_FOUND/);
  assert.equal(checkRepair(data,{id:'P061',expectedRevision:'1',body:{businessPointId:'P061.outlet'}},{revision:'2'}),false);
});

test('清除覆盖跟随机组变化，恢复默认持续使用方案值，保存回读保留来源',()=>{
  const settings=settingsFrom();
  const value=()=>effectivePeriod(settings,'G1','P001');
  settings.groups.set('G1',20);
  settings.pumps.set('P001',30);
  assert.equal(value().seconds,30);
  settings.pumps.delete('P001');
  assert.deepEqual(value(),{seconds:20,source:'机组继承'});
  settings.pumps.set('P001','default');
  settings.groups.set('G1',30);
  assert.deepEqual(value(),{seconds:15,source:'恢复默认'});
  const {scope}=buildScope(pressureGroups(pumps().data),true,new Set(['P061','P062']),settings);
  assert.deepEqual(settingsFrom(JSON.parse(JSON.stringify(scope))),settings);
});

test('仅创建新组，失败逐项分开，未知停止，失权或过期不再提交',async()=>{
  const targets=['used','ok','failed','lost','unsent'].map(id=>({id,members:['P001']}));
  const groups=[{groupId:'used',members:['P001']}], writes=[];
  const api={read:async()=>({writable:true,groups}),change:async command=>{
    writes.push(command.id);
    if(command.id==='failed')throw {status:409};
    if(command.id==='lost')throw {status:503};
    groups.push({groupId:command.id,revision:'1',members:command.body.members});
    return {revision:'1'};
  }};
  const yes=()=>true;
  const result=await createGroups(api,targets,yes,yes);
  assert.deepEqual(result.map(r=>r.status),['已占用','已确认','修订冲突','待查证']);
  assert.deepEqual(writes,['ok','failed','lost']);
  assert.deepEqual(await createGroups(api,targets,yes,()=>false),[]);
  assert.equal((await createGroups(api,targets,()=>false,yes))[0].status,'预检失效');
  await assert.rejects(createGroups({read:async()=>{throw {status:403};}},targets,yes,yes),{status:403});
  assert.equal(writes.length,3);
});

const state=value=>({
  templateSource:{templateId:'temperature',templateRevision:'1'},localRevision:2,
  draft:{graphId:'g',revision:'7',editor:{positions:{}},graph:{nodes:[{
    operatorType:'gewu.member.association',nodeId:'associate',packageDigest:'sha256:'+'1'.repeat(64),
    catalogGeneration:'1',configJson:JSON.stringify({validForMillis:value,members:['P101','P102']})
  }]}}
});
test('三方按声明和稳定节点定位，默认随版，覆盖冲突需裁决，原来源、成员和布局保持',()=>{
  const items=templates(), s=state(20000);
  assert.equal(compareTemplate(items,state(15000)).choice,'latest');
  const diff=compareTemplate(items,s);
  assert.equal(diff.choice,'');
  assert.throws(()=>upgradePatch('plant-a',s,diff,''));
  for(const choice of ['local','latest']){
    const out=upgradePatch('plant-a',s,diff,choice);
    assert.deepEqual(JSON.parse(out.graph.nodes[0].configJson),{
      validForMillis:choice==='local'?20000:30000,members:['P101','P102']});
    assert.deepEqual(out.editor.positions,{});
    assert.equal(s.templateSource.templateRevision,'1');
    assert.throws(()=>compareTemplate(items,{...s,draft:{...s.draft,...out}}),/最新/);
  }
  items[0].revisions[1].parameters[0].range.min='30000';
  assert.throws(()=>upgradePatch('plant-a',s,compareTemplate(items,s),'local'));
  items[0].revisions[1].outputs.push({id:'new'});
  assert.throws(()=>compareTemplate(items,s),/不兼容/);
});
