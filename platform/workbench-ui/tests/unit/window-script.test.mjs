import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {windowMaterial} from '../../src/preview/window-script.js';
import {inspectScript} from '../../src/preview/isolated-trial.js';

function fixture(){
  const plan={graph:{spaceId:'plant',graphId:'g',graphRevision:'1'},planFingerprint:'sha256:'+'1'.repeat(64)};
  const graph={
    nodes:['source','window','equal'].map(nodeId=>({nodeId,configJson:JSON.stringify({policy:'STRICT'})})),
    edges:[['source','window'],['window','equal']].map(([a,b])=>({
      from:{nodeId:a,portId:'out'},to:{nodeId:b,portId:'in'}}))
  };
  const scenario={status:'PRECHECKED',kind:'WINDOW',clocks:{window:'EVENT_TIME',equal:'EVENT_TIME'},
    points:[{member:'P101',businessPointId:'P101.temperature',deviceId:'device',fieldPath:'properties.temperature',
      type:'FLOAT64',unit:'℃'}]};
  const event=JSON.stringify({value:{entityKey:{data:{value:'P101'}},eventTime:{data:{epochSeconds:'2',nanoAdjustment:7000000}},
    payload:{data:{values:{value:{kind:'decimal',data:{value:'12.000000'}}}}}}});
  const script={sampleVersion:'sample',clockScriptId:'clock',expectationId:'expected',expectedThrough:10000,
    expected:[{atMillis:10000,value:'12'}],steps:[
      {atMillis:3000,kind:'DATA',event,source:'P101',throughMillis:null,receivedMillis:2500},
      {atMillis:3000,kind:'RESTART',event:null,source:null,throughMillis:null,receivedMillis:null},
      {atMillis:11000,kind:'PROGRESS',event:null,source:'P101',throughMillis:10000,receivedMillis:null}
    ]};
  const file=(extra={})=>new Blob([JSON.stringify({plan,scriptJson:JSON.stringify(script),...extra})]);
  return {script,graph,scenario,plan,file};
}

test('本地脚本摘要对应工作台原文，保留成员、业务测点、原采样和首次接收时间',async()=>{
  const {script,graph,scenario,plan,file}=fixture();
  const material=await windowMaterial(file(),plan,graph,scenario);
  assert.equal(material.scriptDigest,'sha256:'+createHash('sha256').update(JSON.stringify(script)).digest('hex'));
  assert.equal(material.inputs[0].businessPointId,'P101.temperature');
  assert.equal(material.inputs[0].sourceId,'P101');
  assert.deepEqual(material.steps[0],{at:3000,kind:'sample',point:'P101',sampled:2007,received:2500,value:12});
  assert.equal(inspectScript(material.steps,{...material,trusted:['P101']}).progress.get('P101'),10000);
  assert.throws(()=>inspectScript(material.steps,{...material,trusted:[]}));
});

test('错修订、夹带目标、无来源、无可信进度或事件冒用成员均不能构造同窗材料',async()=>{
  const {script,graph,scenario,plan,file}=fixture();
  const load=(extra={},g=graph,s=scenario)=>windowMaterial(file(extra),plan,g,s);
  await assert.rejects(load({plan:{...plan,graph:{...plan.graph,graphRevision:'2'}}}));
  await assert.rejects(load({targets:[]}));
  await assert.rejects(load({},{...graph,edges:graph.edges.slice(1)}));
  await assert.rejects(load({},graph,{...scenario,clocks:{}}));
  await assert.rejects(load({},graph,{...scenario,status:'BLOCKED'}));
  script.steps[0].source='P102';
  await assert.rejects(load());
});
