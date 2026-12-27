import test from 'node:test';
import assert from 'node:assert/strict';
import {groupTargets,outputPorts,selection,setMode,issue,readPanel,withTargets}
  from '../../src/graph/outputs/scenario-targets.js';
import {numberedChange} from '../../src/graph/scenario-plan.js';

const row={id:'each',spaceId:'plant',objectId:'U01',kind:'HTTP',bindingRevision:'3',authorized:true,
  fields:{dp:{type:'FLOAT64',unit:'MPa'}}};
const port=outputPorts({nodes:[{nodeId:'calc',ports:[{portId:'row',direction:'OUTPUT',
  fields:[{path:'dp',type:'FLOAT64',unit:'MPa'},{path:'partial',type:'FLOAT64',unit:'MPa',kind:'PARTIAL'},
    {path:'mean',type:'FLOAT64',unit:'℃'}]}]}]})[0];
const editor={layout:'keep',scenarioPlan:{selection:{kind:'PRESSURE',groupId:'U01'},bindingDigest:'sha256:'+'a'.repeat(64),
  groupRevision:'2',editSequence:6,targets:[]}};

test('同组同空间取已授权标量，重复目标、跨组和无权项不参与',()=>{
  const denied={...row,id:'no',authorized:false};
  const other={...row,id:'other',objectId:'U02'};
  assert.deepEqual(groupTargets([row,denied,other],'plant','U01'),[row]);
  assert.deepEqual(groupTargets([row,row],'plant','U01'),[]);
  assert.deepEqual(groupTargets([row],'other','U01'),[]);
});

test('发布选择独立保存，原工作台只收到目标引用与修订，旧布局不改',()=>{
  const second={...row,id:'period'};
  const one=selection(row,port),two=selection(second,port);
  setMode(two,'PERIODIC');
  const next=withTargets(editor,port,[one,two],[row,second]);
  two.periodMillis=7000;
  const copy=readPanel(next);
  assert.deepEqual(copy.selections.map(s=>s.periodMillis),[0,5000]);
  copy.selections[0].fields.dp='bad';
  assert.equal(next.publicationPanel.selections[0].fields.dp,'dp');
  assert.deepEqual(next.scenarioPlan.targets,[{id:'each',bindingRevision:'3'},{id:'period',bindingRevision:'3'}]);
  assert.equal(numberedChange({editor},{editor:next}).editor.scenarioPlan.editSequence,7);
  assert.deepEqual(withTargets(next,port,[],[]),editor);
  assert.equal(readPanel(editor),null);
  assert.throws(()=>withTargets(editor,port,[one,one],[row]),/DUPLICATE/);
  next.scenarioPlan.targets.reverse();
  assert.throws(()=>readPanel(next),/BINDING_MISMATCH/);
});

test('比较字段、周期与点阶段遵循发布契约，换版和失权均失效',()=>{
  const one=selection(row,port);
  setMode(one,'ON_CHANGE');
  assert.match(issue(one,row,port),/COMPARE_FIELDS/);
  one.compare=['dp'];
  assert.equal(issue(one,row,port),'');
  assert.match(issue(one,{...row,kind:'POINT'},port),/POINT_BINDING/);
  setMode(one,'PERIODIC');
  assert.deepEqual(one.compare,[]);
  for(const n of [0,-1,1.5,Number.MAX_SAFE_INTEGER+1]){
    one.periodMillis=n;
    assert.match(issue(one,row,port),/PERIOD_CONFIG/);
  }
  setMode(one,'EVERY_RESULT');
  one.stage='UPDATES_AND_FINAL';
  assert.match(issue(one,{...row,kind:'POINT'},port),/POINT_BINDING/);
  assert.match(issue(one,{...row,bindingRevision:'4'},port),/TARGET_SCOPE/);
  assert.match(issue(one,null,port),/TARGET_SCOPE/);
});

test('字段缺失、分支限定、单位或小数位不符不可使用',()=>{
  for(const dp of ['partial','mean','missing'])
    assert.match(issue({...selection(row,port),fields:{dp}},row,port),/TARGET_FIELDS/);
  const decimal={...row,fields:{dp:{type:'DECIMAL:12:2',unit:'MPa'}}};
  const output={...port,fields:[{path:'dp',type:'DECIMAL',unit:'MPa',outputSpec:{type:'DECIMAL:12:3'}}]};
  assert.equal(selection(decimal,output).fields.dp,'');
  assert.match(issue(selection(row,port),decimal,output),/TARGET_FIELDS/);
});
