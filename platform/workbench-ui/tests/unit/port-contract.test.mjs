import test from 'node:test';
import assert from 'node:assert/strict';
import {GraphApi} from '../../src/api/graph-api.js';
import {portDecision} from '../../src/graph/port-contract.js';
import {sourceKey,upstreamFields} from '../../src/graph/form-model.js';
import {GraphEditor,fieldReferences,withReferences} from '../../src/graph/graph-editor.js';
import {graphDiagnostics} from '../../src/graph/diagnostics.js';

const from={nodeId:'source',portId:'reading'},to={nodeId:'pair',portId:'outlet'};
const edge={edgeId:'wire',from,to};
const digest='sha256:'+'a'.repeat(64);
const binding={operatorType:'test.node',packageDigest:digest,catalogGeneration:'1'};
const graph={nodes:[{...binding,nodeId:'source',configJson:'{}'},
  {...binding,nodeId:'pair',configJson:'{"valueField":"pressure"}'}],edges:[]};
function model(code='MATCH'){
  const common={min:1,max:1,kinds:['INPUT'],requirements:[],checks:[]};
  const output={direction:'OUTPUT',portId:'reading',fields:[{path:'pressure',type:'DECIMAL',unit:'MPa'}],
    guidance:{...common,checks:[{...to,code,fieldPath:code==='MATCH'?null:'pressure'}]}};
  const input={direction:'INPUT',portId:'outlet',guidance:common};
  return {status:'PARTIAL',diagnostics:[],nodes:graph.nodes.map((node,i)=>({...node,
    validationAttempt:'v1',normalizedConfigJson:node.configJson,ports:[i?input:output]}))};
}
test('兼容候选限定精确绑定、方向与剩余连接数，过时代次不推荐',()=>{
  const current=model();
  assert.equal(portDecision(graph,current,from,to).match,true);
  assert.match(portDecision(graph,current,to,from).error,/方向/);
  assert.match(portDecision({...graph,edges:[edge]},current,from,to).error,/已经连接/);
  const occupied={...graph,edges:[{...edge,from:{...from,nodeId:'another'}}]};
  assert.match(portDecision(occupied,current,from,to).error,/上限/);
  for(const row of current.nodes){
    row.catalogGeneration='2';
    assert.equal(portDecision(graph,current,from,to).match,undefined);
    row.catalogGeneration='1';
  }
});
test('错误定位到下游端口和字段，不能继承错误接线的同名值',()=>{
  const linked={...graph,edges:[edge]};
  for(const [code,label] of [['FIELD_TYPE_MISMATCH','类型'],['FIELD_UNIT_MISMATCH','单位'],
    ['FIELD_MISSING','缺少'],['FIELD_NULLABLE','为空']]){
    const analysis=model(code);
    assert.match(portDecision(graph,analysis,from,to).error,new RegExp(label+'.*pressure'));
    assert.deepEqual(upstreamFields(linked,analysis,'pair'),[]);
  }
  const [issue]=graphDiagnostics([{code:'INPUT_FIELD_MISSING',edgeId:'wire',severity:'ERROR',fieldPath:'pressure'}],
    linked,{},node=>node.nodeId);
  assert.equal(issue.target.nodeId,'pair');
  assert.equal(issue.target.focusPort,'outlet');
});
test('断线与撤销保留精确来源，改值或替换目标包不沿用旧参数绑定',()=>{
  const linked={...graph,edges:[edge]};
  const [field]=upstreamFields(linked,model(),'pair');
  const ref={parameter:'valueField',nodeId:'source',portId:'reading',toPort:'outlet',
    fieldId:'pressure',key:sourceKey(field)};
  const editor=new GraphEditor({},()=>{});
  const draft={graphId:'demo',revision:'1',title:'压力',graph:linked,editor:{positions:{}}};
  draft.editor=withReferences(draft,graph.nodes[1],[ref]);
  const templateSource={templateId:'pump',templateRevision:'9007199254740993'};
  editor.install({...draft,templateSource});
  editor.edit({graph});
  assert.deepEqual(editor.state.templateSource,templateSource);
  const input=editor.input(editor.state.draft);
  assert.equal(JSON.parse(input.editorStateJson).fieldReferences[0].key,ref.key);
  assert.equal(JSON.stringify(input).includes('templateSource'),false);
  assert.equal(fieldReferences(editor.state.draft)[0].key,ref.key);
  assert.notEqual(sourceKey({...field,toPort:'inlet'}),ref.key);
  for(const change of [{configJson:'{}'},{catalogGeneration:'2'}]){
    editor.edit({graph:{...graph,nodes:[graph.nodes[0],{...graph.nodes[1],...change}]}});
    assert.deepEqual(fieldReferences(editor.state.draft),[]);
    editor.edit({graph:linked,editor:draft.editor});
    assert.equal(fieldReferences(editor.state.draft)[0].key,ref.key);
  }
});
test('损坏的候选、重复检查与错误修订均拒绝，旧版无提示仍可预览',async()=>{
  const analysis=model();
  const response={analysis,graphId:'pump',saveId:'save',revision:'7',inputFingerprint:digest};
  const api=new GraphApi({call:async()=>response,checked:async(work,parse)=>parse(await work)},'plant');
  const preview=()=>api.preview('pump',{saveId:'save',expectedRevision:'7'});
  await preview();
  const port=analysis.nodes[0].ports[0];
  port.guidance.checks.push({...to,code:'MATCH'});
  await assert.rejects(preview(),/RESPONSE_INVALID/);
  port.guidance.checks=[{...to,code:'UNKNOWN'}];
  await assert.rejects(preview(),/RESPONSE_INVALID/);
  delete port.guidance;
  await preview();
  response.revision='8';
  await assert.rejects(preview(),/RESPONSE_INVALID/);
});
