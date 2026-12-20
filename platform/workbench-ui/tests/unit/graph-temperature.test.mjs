import {test} from 'node:test';
import assert from 'node:assert/strict';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};
import {connectionError,recommendations,sampleNodes,sampleOptions} from '../../src/graph/temperature.js';
import {checkpoint,differences,parseCheckpoint} from '../../src/graph/local-draft.js';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {upstreamFields} from '../../src/graph/form-model.js';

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
