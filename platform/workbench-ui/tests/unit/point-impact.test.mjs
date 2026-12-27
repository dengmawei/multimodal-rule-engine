import test from 'node:test';
import assert from 'node:assert/strict';
import {frozenPointInputs,verifyPointWrites} from '../../src/graph/frozen-point-inputs.js';
import {pointDetail} from '../../src/assets/point-activity.js';
import {checkReport} from '../../src/graph/outputs/point-dependencies.js';

const key=(assetId,businessPointId)=>({assetId,businessPointId});
const inlet=key('pump','in'),outlet=key('pump','out'),other=key('second','in');
const inputs=[{...inlet,nodeId:'input',portId:'inlet'},{...outlet,nodeId:'input',portId:'outlet'},
  {...other,nodeId:'input',portId:'inlet'}];
const makeNode=nodeId=>({nodeId,operatorType:'gewu.result.publish',configJson:'{"kind":"POINT","bindingRevision":"8"}'});
const link=(portId,nodeId)=>({from:{nodeId:'input',portId},to:{nodeId,portId:'result'}});
const draft={graphId:'graph',revision:'7',graph:{
  nodes:[{nodeId:'input',operatorType:'asset.input'},makeNode('a'),makeNode('b')],
  edges:[link('inlet','a'),link('outlet','b')]
}};
const write=(nodeId,source)=>({nodeId,bindingRevision:'8',point:key('pump',nodeId),field:'value',
  inputs:[{point:source,kind:'TRIGGER',role:'pressure'}]});
const plan={graphId:'graph',graphRevision:'7',directoryRevision:'9',writes:[write('a',inlet),write('b',outlet)]};

test('同一来源的独立端口和同角色异实例不形成伪依赖，少报或混用实际输入被拒绝',()=>{
  assert.equal(verifyPointWrites(draft,inputs,plan),plan);
  for(const source of [other,outlet]){
    assert.throws(()=>verifyPointWrites(draft,inputs,{...plan,writes:[write('a',source),write('b',outlet)]}));
  }
  assert.throws(()=>verifyPointWrites(draft,inputs,{...plan,writes:[write('a',inlet)]}));
  const joined=structuredClone(draft);
  joined.graph.edges.push(link('outlet','a'));
  assert.throws(()=>verifyPointWrites(joined,inputs,plan));
});

test('授权输入必须逐个匹配空间、修订、指纹和角色，同一实例端口不能返回两条候选',async()=>{
  const fingerprint='sha256:'+'2'.repeat(64);
  const body={spaceId:'plant',graphId:'graph',revision:'7',planFingerprint:fingerprint,inputs};
  const fetch=patch=>frozenPointInputs({space:'plant',client:{
    call:path=>{assert.equal(path,'/api/workbench/spaces/plant/graphs/graph/revisions/7/point-inputs');return {...body,...patch};},
    checked:(result,validate)=>validate(result)
  }},draft,fingerprint,null);
  assert.deepEqual(await fetch({}),inputs);
  for(const patch of [{spaceId:'plant2'},{revision:'8'},{graphId:'alt'},{planFingerprint:'bad'},
    {inputs:[]},{inputs:[...inputs,inputs[0]]}])await assert.rejects(fetch(patch));
});

test('只接受覆盖候选的预检结果，残缺回路或错版不能放行',()=>{
  const edges=plan.writes.map(w=>({from:w.inputs[0].point,to:w.point,kind:'TRIGGER',role:'pressure',graphId:'graph',
    graphRevision:'7',nodeId:w.nodeId,field:w.field,bindingRevision:'8',phase:'CANDIDATE'}));
  const ok={edges,issues:[],cycle:[],directoryRevision:'9'};
  assert.equal(checkReport(ok,plan),ok);
  const back={...edges[0],phase:'BOUND',graphId:'other',from:edges[0].to,to:edges[0].from};
  const closed={...ok,edges:[...edges,back],issues:['DEPENDENCY_CYCLE'],cycle:[edges[0],back]};
  assert.equal(checkReport(closed,plan),closed);
  for(const patch of [{graphRevision:'6'},{bindingRevision:'7'},{nodeId:'b'},{field:'other'}]){
    assert.throws(()=>checkReport({...closed,cycle:[{...edges[0],...patch},back]},plan));
  }
  for(const patch of [{edges:edges.slice(1)},{directoryRevision:'10'},{issues:['DEPENDENCY_CYCLE'],cycle:edges},
    {edges:[...edges,edges[0]]},{issues:['UNKNOWN']}])assert.throws(()=>checkReport({...ok,...patch},plan));
});

test('详情隐藏无权观测，不把缺口当成追平，保留精确游标',()=>{
  const cursor={mode:'FIRST',id:'first',startAfter:'9007199254740992',verifiedThrough:'9007199254740993',
    confirmed:'9007199254740993',state:'CURRENT',count:1,recovered:0,invalidations:0};
  const row={spaceId:'plant',point:inlet,directoryRevision:'9',source:'DIRECT',upstream:[],downstream:[],
    restricted:false,bindingRevision:'1',activity:{bindingRevision:'1',epoch:'2',sequence:'4',position:cursor.confirmed,
      value:'0.75',invalidReason:null,eventId:'new',observedAt:'2026-12-23T00:00:21Z',
      sampleTime:'2026-12-23T00:00:20Z',cause:null,subscriptions:[cursor]}};
  const verify=value=>pointDetail(value,'plant',inlet,'9');
  assert.equal(verify(row),row);
  assert.throws(()=>verify({...row,restricted:true}));
  assert.throws(()=>verify({...row,activity:{...row.activity,invalidReason:'EXPIRED'}}));
  assert.throws(()=>verify({...row,activity:{...row.activity,position:'9007199254740994'}}));
  assert.throws(()=>verify({...row,bindingRevision:'2'}));
  assert.equal(verify({...row,activity:null}).activity,null);
});
