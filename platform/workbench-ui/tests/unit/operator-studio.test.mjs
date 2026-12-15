import test from 'node:test';
import assert from 'node:assert/strict';
import {formModel,readForm,upstreamFields,matchingParameters} from '../../src/graph/form-model.js';
import {OperatorImport} from '../../src/catalog/operator-import.js';

test('通用参数按声明保留零、关闭和省略，拒绝精度损失和数值拼接',()=>{
  const {fields}=formModel(JSON.stringify({type:'object',properties:{factor:{type:'number',default:0},
    include:{type:'boolean',default:true},note:{type:'string'}}}),{include:false});
  assert.deepEqual(readForm(fields),{factor:0,include:false});
  fields[0].value='1,"other":1';
  assert.throws(()=>readForm(fields));
  fields[0].value='9007199254740993';
  assert.throws(()=>readForm(fields));
  assert.throws(()=>formModel('{"type":"object","properties":{"a":{"type":"array"}}}',{}),/CUSTOM_FORM/);
});

test('不以失效的目录代次提供上游字段',()=>{
  const node={nodeId:'first',catalogGeneration:'1',packageDigest:'d'};
  const graph={nodes:[node],edges:[{from:{nodeId:'first',portId:'out'},to:{nodeId:'next',portId:'in'}}]};
  const analysis={nodes:[{...node,ports:[{portId:'out',direction:'OUTPUT',fields:[{path:'x'}]}]}]};
  assert.equal(upstreamFields(graph,analysis,'next')[0].path,'x');
  node.catalogGeneration='2';
  assert.deepEqual(upstreamFields(graph,analysis,'next'),[]);
});

test('接纳和安装丢失响应后查询原身份，拒绝跨空间或摘要不符的回执',async()=>{
  const paths=[];
  const receipt={spaceId:'area',uploadId:'upload',operationId:'original'};
  const task=new OperatorImport({call:async(path,method,body)=>{
    paths.push(path);
    if(path.endsWith('/uploads')){
      assert.equal(body.identity.actorId,'publisher');
      assert.equal(body.identity.requestId,task.requestId);
      assert.equal(body.expectedSize,'3');
      return receipt;
    }
    if(method==='PUT'||method==='POST')throw new Error('RESULT_UNKNOWN');
    if(path.endsWith('/original'))return {...receipt,status:'SUCCEEDED',packageDigest:task.digest};
    return {...receipt,status:'SUCCEEDED',operationId:'install',packageState:'AVAILABLE',packageDigest:task.digest};
  }},'area','publisher');
  await task.select(new File(['abc'],'demo.zip'));
  assert.equal(task.digest,'sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
  await assert.rejects(task.upload(),/RESULT_UNKNOWN/);
  assert.throws(()=>task.accept({...receipt,spaceId:'other'}));
  await task.query();
  assert.equal(task.phase,'UPLOADED');
  await assert.rejects(task.install(),/RESULT_UNKNOWN/);
  assert.throws(()=>task.installed({...receipt,packageDigest:'other'}));
  await task.query();
  assert.equal(task.phase,'AVAILABLE');
  assert.equal(paths[2],'/api/t02/spaces/area/operations/original');
  assert.equal(paths[4],'/api/t05/spaces/area/requests/'+task.installId);
});

test('参数复用要求同类型、同包、同代次和唯一解析值',()=>{
  const node={nodeId:'source',packageDigest:'d',operatorType:'test',catalogGeneration:'2',configJson:'{}'};
  const graph={nodes:[{...node,nodeId:'target'}]};
  const ref={graph:{nodes:[node]},analysis:{status:'VALID',nodes:[{...node,normalizedConfigJson:'{"x":1}'}]}};
  assert.equal(matchingParameters(graph,ref).length,1);
  ref.analysis.nodes.push({...node,normalizedConfigJson:'{"x":2}'});
  assert.deepEqual(matchingParameters(graph,ref),[]);
  ref.analysis.nodes.pop();
  graph.nodes[0].catalogGeneration='3';
  assert.deepEqual(matchingParameters(graph,ref),[]);
});
