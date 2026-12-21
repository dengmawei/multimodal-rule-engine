import {test} from 'node:test';
import assert from 'node:assert/strict';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};
import {connectionError,recommendations,sampleNodes,sampleOptions,temperaturePoint} from '../../src/graph/temperature.js';
import {readFileSync} from 'node:fs';
import {checkpoint,differences,parseCheckpoint} from '../../src/graph/local-draft.js';
import {GraphApi} from '../../src/api/graph-api.js';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {upstreamFields} from '../../src/graph/form-model.js';
import {firstProblem,graphDiagnostics} from '../../src/graph/diagnostics.js';

const packages=Object.entries(guides).map(([packageDigest,guide])=>({
  ...guide,packageDigest,catalogGeneration:'2',selection:'LISTED',state:'AVAILABLE'
}));
const items=sampleOptions(packages).map(stage=>stage.items[0]);
const nodes=sampleNodes(items,'plant-a');
const graph={nodes,edges:[],terminals:[]};
const draft={graphId:'g',revision:'8',graph,title:'均温',editor:{}};
const from={nodeId:nodes[0].nodeId,portId:'reading'};
const to={nodeId:nodes[1].nodeId,portId:'sample'};
const analysis={nodes:nodes.map((n,i)=>({nodeId:n.nodeId,catalogGeneration:'2',packageDigest:n.packageDigest,
  ports:items[i].ports.map(port=>({...port,fields:[{path:'temperature',type:'FLOAT64'}]}))}))};

test('从授权机组按模板选一个点，两份配置引用同一实际来源，拒绝错绑和残缺成员',()=>{
  const before=JSON.parse(readFileSync(new URL('../../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json',import.meta.url)));
  before.ref.spaceId=before.stream.ref.spaceId='another';
  before.stream.ref.sourceInstanceId='source-two';
  const group={groupId:'G1',members:before.members};
  const diff={before,missing:[],bindingChanges:[]};
  const assets=before.members.map(assetId=>{
    const binding=before.bindings[assetId];
    return {assetId,points:[{...before.template,type:'FLOAT64',businessPointId:binding.businessPointId,
      binding:{...binding,stream:before.stream.ref}}]};
  });
  const directory={spaceId:'another',assets};
  const choice=temperaturePoint(directory,group,diff);
  const [input,associate]=sampleNodes(items,'another',choice).map(node=>JSON.parse(node.configJson));
  assert.equal(input.sourceInstanceId,'source-two');
  assert.equal(input.templatePointId,before.template.templatePointId);
  assert.deepEqual(input.snapshot,before.ref);
  assert.deepEqual(associate.snapshot,before.ref);
  assert.deepEqual(associate.members,group.members);
  for(const change of [{missing:['P102']},{bindingChanges:['P101']}])
    assert.throws(()=>temperaturePoint(directory,group,{...diff,...change}));
  for(const change of [{fieldPath:'properties.nde'},{deviceId:'D1'},{bindingRevision:'2'},{stream:{...before.stream.ref,parserRevision:'4'}}]){
    const edited=structuredClone(directory);
    Object.assign(edited.assets[1].points[0].binding,change);
    assert.throws(()=>temperaturePoint(edited,group,diff));
  }
});

test('固定样本只复用原包配置，核对空间、摘要、准入和两份快照',()=>{
  assert.equal(nodes.length,4);
  assert.equal(sampleOptions(packages)[2].items.length,2);
  const [input,associate]=nodes.map(n=>JSON.parse(n.configJson));
  assert.deepEqual(input.snapshot,associate.snapshot);
  assert.deepEqual(associate.members,['P101','P102']);
  assert.throws(()=>sampleNodes(items,'other'));
  for(const change of [{packageDigest:items[1].packageDigest},{selection:'RESTRICTED'},{packageVersion:'9'}])
    assert.throws(()=>sampleNodes([{...items[0],...change},...items.slice(1)],'plant-a'));
});

test('推荐连接同时核对端口方向、代次、事件类别和占用',()=>{
  assert.deepEqual(recommendations(graph,analysis,from),[{node:nodes[1],port:'sample'}]);
  assert.deepEqual(recommendations(graph,{nodes:[]},from),[]);
  assert.deepEqual(recommendations(graph,{nodes:analysis.nodes.map(n=>({...n,catalogGeneration:'3'}))},from),[]);
  assert.match(connectionError(graph,from,{nodeId:nodes[2].nodeId,portId:'collection'}),/缺少成员集合/);
  assert.deepEqual(recommendations({...graph,edges:[{from,to}]},analysis,from),[]);
});

test('缺绑期间隐藏失效上游字段，重新解析后按原端口恢复',()=>{
  const linked={...graph,edges:[{edgeId:'edge',from,to}]};
  const errors=[{nodeId:from.nodeId,code:'BINDING_MISSING',severity:'ERROR'}];
  assert.deepEqual(upstreamFields(linked,{...analysis,diagnostics:errors},to.nodeId),[]);
  assert.equal(upstreamFields(linked,analysis,to.nodeId)[0].path,'temperature');
});

test('关联和输入同时失效时沿边定位上游，忽略先返回的提示',()=>{
  const linked={...graph,edges:[{edgeId:'edge',from,to}]};
  const issues=[
    {nodeId:to.nodeId,code:'SNAPSHOT_MISMATCH',severity:'ERROR'},
    {nodeId:from.nodeId,code:'NOTICE',severity:'WARNING'},
    {nodeId:from.nodeId,code:'BINDING_MISSING',severity:'ERROR',portId:'reading',fieldPath:'properties.de'}
  ];
  const first=firstProblem(graphDiagnostics(issues,linked,{},n=>n.nodeId),linked);
  assert.equal(first.code,'BINDING_MISSING');
  assert.equal(first.message,'reading · properties.de');
});

test('修订冲突不把未提交内容重放到新基准，节点数量相同时仍可看参数差异',async()=>{
  const server={...draft,revision:'9'};
  const editor=new GraphEditor({get:async()=>server,save:()=>assert.fail()},()=>{});
  editor.install(draft);
  editor.edit({graph:{...graph,nodes:nodes.map(n=>({...n,configJson:'{}'}))}});
  const copy=parseCheckpoint(JSON.stringify(checkpoint(editor.state)));
  assert.throws(()=>parseCheckpoint(JSON.stringify({...copy,localRevision:-1})));
  const restored=new GraphEditor({get:async()=>server},()=>{});
  await restored.restoreLocal(copy);
  assert.equal(restored.state.conflict,true);
  assert.equal(restored.state.draft.revision,'8');
  assert.equal(differences(server,restored.state.draft).length,4);
  await restored.save();
  assert.equal(restored.state.saving,null);
  assert.equal(restored.state.error,null);
});

test('创建结果未知时只查原创建，不另建规则',async()=>{
  const calls=[];
  const editor=new GraphEditor({
    create:async input=>{calls.push(input);throw new Error('RESULT_UNKNOWN');},
    queryCreate:async id=>{calls.push(id);return {graphId:'g'};},get:async()=>draft
  },()=>{});
  await editor.create('均温');
  await editor.create('另一份');
  await editor.recoverCreate('submit');
  await editor.recoverCreate('query');
  assert.equal(calls.length,2);
  assert.equal(calls[1],calls[0].requestId);
  assert.equal(editor.state.draft.graphId,'g');
});

test('试算只接收本修订、节点和输入对应的报告，拒绝错位的成员采样',async()=>{
  const raw='{"deviceId":"D1","timestamp":100,"properties":{"de":10,"nde":41}}';
  const request={graphRevision:'8',planFingerprint:items[0].packageDigest,selectedNodeId:to.nodeId,messages:[raw]};
  const reading={deviceId:'D1',pointCode:'de',businessPointId:'bp101de',assetId:'P101',
    position:0,sampleTime:'100',temperature:10};
  const step={position:0,raw,reading,complete:false,meanC:null,output:null,members:[
    {assetId:'P101',status:'VALID',sample:reading},{assetId:'P102',status:'NOT_SEEN',sample:null}
  ]};
  const report={graphId:'g',graphRevision:'8',planFingerprint:request.planFingerprint,selectedNodeId:to.nodeId,
    groupId:'G1',snapshotDigest:JSON.parse(nodes[0].configJson).snapshot.contentDigest,steps:[step]};
  let response=report;
  const api=new GraphApi({
    call(path,method,body){
      assert.equal(path,'/api/workbench/spaces/plant-a/graphs/g/point-trial');
      assert.equal(method,'POST');
      assert.deepEqual(body,request);
      return response;
    },
    checked:async(value,check)=>check(value)
  },'plant-a');
  assert.deepEqual(await api.pointTrial('g',request),report);
  for(const mismatch of [{graphRevision:'9'},{selectedNodeId:null},{planFingerprint:items[1].packageDigest},
    {steps:[]},{steps:[{...step,raw:'{}'}]},{steps:[{...step,meanC:10}]},
    {steps:[{...step,members:[{...step.members[0],sample:{...reading,position:2}}]}]}]){
    response={...report,...mismatch};
    await assert.rejects(api.pointTrial('g',request),/RESPONSE_INVALID/);
  }
});
