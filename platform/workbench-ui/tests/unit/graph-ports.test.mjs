import assert from 'node:assert/strict';
import test from 'node:test';
import {GraphApi} from '../../src/api/graph-api.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
import {readback} from '../acceptance/graph-ports-readback.mjs';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {upstreamFields,sourceKey} from '../../src/graph/form-model.js';
import {changedNodes,downstream,reviewGraph,pointConfig,portLabel,portUnit,inheritedUnits,strictChangeError} from '../../src/graph/graph-review.js';
import {timeContext,timeError,timeMode} from '../../src/graph/branch-time.js';
import {graphFixture,analysis,sample} from '../fixtures/graph-ports.mjs';
import runtime from '../../../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json' with {type:'json'};
import legacy from '../../../contract-json/src/test/resources/workbench/v1/draft.json' with {type:'json'};
import expected from '../../../contract-json/src/test/resources/workbench/v1/save.json' with {type:'json'};

const strict={timeSource:runtime.samples[0].reading.timeSource,policy:runtime.waiting.policy,waitMillis:'3000'};
const apiFor=value=>new GraphApi({call:async()=>value,checked:async(work,parse)=>parse(await work)},'demo');
const read=(graph,proof)=>apiFor({...legacy,graphJson:JSON.stringify(graph),analysis:proof}).get('temperature');

test('旧版原文和未知精度随标题编辑无损保存，修改节点仍提交本地参数',async()=>{
  const editor=new GraphEditor(apiFor(legacy),()=>{},()=>expected.saveId);
  await editor.load(legacy.graphId);
  editor.edit({title:expected.title});
  assert.deepEqual(editor.input(editor.state.draft),expected);
  const graph=editor.state.draft.graph;
  const configJson='{"threshold":0.1234567890123456789}';
  editor.edit({graph:{...graph,nodes:[{...graph.nodes[0],configJson}]}});
  const body=editor.input(editor.state.draft);
  assert.equal(JSON.parse(body.graphJson).nodes[0].configJson,configJson);
  assert.equal(body.editorStateJson,legacy.editorStateJson);
});

test('三种截止使用运行向量的枚举，有限延迟与可信进度独立，时间范围拒绝舍入',()=>{
  const graph=graphFixture(),ctx=timeContext(graph,graph.nodes[1],analysis(graph));
  assert.equal(runtime.waiting.marker,undefined);
  assert.equal(timeError(ctx,strict),'');
  const now={...strict,policy:runtime.timely.policy,waitMillis:'0'};
  const delay={...now,waitMillis:'60000'};
  assert.deepEqual([now,delay,strict].map(timeMode),['NOW','DELAY','STRICT']);
  for(const value of [now,delay])assert.equal(timeError(ctx,value),'');
  for(const waitMillis of ['0','001','1.5','-1','60001',{},null,10,'9223372036854775808'])
    assert.ok(timeError(ctx,{...strict,waitMillis}));
  assert.ok(timeError(ctx,{...strict,progressSource:'VERIFIED_MARKER'}));
  assert.ok(timeError(ctx,{...strict,timeSource:'FIRST_RECEIPT'}));
});

test('所有入边须逐一有证，其他分支、旧代次、缺证、断线、来源错误均不能补足完整性',()=>{
  const graph=graphFixture(),node=graph.nodes[1];
  const allowed=proof=>!timeError(timeContext(graph,node,proof),strict);
  assert.ok(allowed(analysis(graph,'BOUNDED_DISORDER')));
  assert.equal(allowed(analysis(graph,'NONE')),false);
  for(const change of [
    a=>a.nodes[1].branchTime.timeSources[0].inputs[1].edgeId='mean',
    a=>a.nodes[1].branchTime.timeSources[0].inputs.pop(),
    a=>a.nodes[0].ports.pop(),a=>a.nodes[0].catalogGeneration='2',
    a=>a.nodes[1].catalogGeneration='2',a=>delete a.nodes[1].branchTime,
    a=>a.status='FAILED',
    a=>a.diagnostics.push({nodeId:'window',severity:'ERROR',code:'TRUSTED_PROGRESS_REQUIRED'})
  ]){
    const proof=analysis(graph);
    change(proof);
    assert.equal(allowed(proof),false);
  }
  graph.edges.shift();
  assert.equal(allowed(analysis(graph)),false);
});

test('测点按角色身份和单位选择，断开保留旧线和原策略，修改后立即标出间接下游',()=>{
  const graph=graphFixture(),proof=analysis(graph);
  const [node,window]=graph.nodes;
  window.configJson=JSON.stringify({branchTime:strict});
  const config=pointConfig(node,proof.nodes[0],['D1.temperature']);
  assert.deepEqual(config,{snapshot:'U01',roles:[{id:'D1.temperature',unit:'℃'}]});
  for(const ids of [[],['other'],['D1.temperature','D1.temperature']])assert.throws(()=>pointConfig(node,proof.nodes[0],ids));
  const next={...graph,nodes:[{...node,configJson:JSON.stringify(config)},...graph.nodes.slice(1)]};
  const editor=new GraphEditor({},()=>{});
  editor.install({graph,analysis:proof,editor:{}});
  editor.edit({graph:next});
  assert.deepEqual([...editor.state.review],['points','window','outputs']);
  assert.equal(editor.state.analysisCurrent,false);
  assert.equal(editor.state.draft.graph.edges.length,3);
  const review=reviewGraph(next,analysis(next),[]);
  assert.ok(review.issues.some(i=>i.code==='BRANCH_TIME_INVALID'));
  assert.ok(review.issues.some(i=>i.code==='PORT_CHANGED'&&i.edgeId==='pump-1'));
  assert.deepEqual(JSON.parse(next.nodes[1].configJson).branchTime,strict);
  assert.deepEqual([...changedNodes(graph,{...graph,edges:graph.edges.slice(1)})],['window','outputs']);
  assert.equal(downstream({edges:[...graph.edges,{from:sample.output,to:sample.inputs[0].from}]},['points']).size,3);
});

test('测点名不替代端口身份，字段路径相同而单位变化时原引用失效',()=>{
  const graph=graphFixture(),proof=analysis(graph);
  const source=proof.nodes[0].ports[0];
  assert.equal(portLabel(graph.nodes[0],source,proof.nodes[0]),'P101 轴温');
  assert.equal(portUnit(source),'℃');
  assert.deepEqual([...inheritedUnits(graph,graph.nodes[1],proof)],[['D1','℃'],['D2','℃']]);
  const [field]=upstreamFields(graph,proof,'window');
  const ref={target:'window',toPort:field.toPort,fieldId:field.path,key:sourceKey(field)};
  source.displayName='新名称';
  assert.deepEqual(reviewGraph(graph,proof,[ref]).issues,[]);
  source.fields[0].unit='K';
  assert.equal(reviewGraph(graph,proof,[ref]).issues[0].code,'FIELD_REFERENCE_INVALID');
  source.fields.push({path:'other',unit:'℃'});
  assert.equal(inheritedUnits(graph,graph.nodes[1],proof).has('D1'),false);
});

test('旧配置和在途编辑不能绕过能力选择，受影响的旧策略可以保留并修复',()=>{
  const graph=graphFixture(),next=graphFixture();
  next.nodes[1].configJson=JSON.stringify({branchTime:strict});
  const contexts=reviewGraph(graph,analysis(graph),[]).contexts;
  assert.equal(strictChangeError(graph,next,contexts),'');
  assert.ok(strictChangeError(graph,next,new Map()));
  assert.ok(strictChangeError(graph,next,reviewGraph(graph,analysis(graph,'NONE'),[]).contexts));
  const stale=analysis(graph);
  stale.nodes[0].pointOptions.roles[1].unit='K';
  const check=reviewGraph(graph,stale,[]);
  assert.equal(check.issues[0].code,'POINT_ROLE_CHANGED');
  assert.ok(strictChangeError(graph,next,check.contexts));
  assert.equal(strictChangeError(next,structuredClone(next),new Map()),'');
  assert.equal(strictChangeError(next,graph,new Map()),'');
});

test('图回读对重复、未知和部分损坏的扩展拒收，不污染无扩展的旧图',async()=>{
  const graph=graphFixture();
  await read(graph,analysis(graph));
  for(const mutate of [
    a=>a.nodes[0].pointOptions.roles.push(a.nodes[0].pointOptions.roles[0]),
    a=>a.nodes[1].branchTime.timeSources.push({}),
    a=>a.nodes[1].branchTime.maxWaitMillis='-1',
    a=>a.nodes[1].branchTime.timeSources[0].inputs[0].progressSource='CLOCK',
    a=>a.nodes[1].branchTime.timeSources[0].inputs[0].edgeId='pump-1',
    a=>a.nodes[0].ports[0].displayName={},
  ]){
    const proof=analysis(graph);
    mutate(proof);
    await assert.rejects(read(graph,proof));
  }
});

test('代理回读脚本固定响应自检，按身份决定是否预览，版本或来源口径漂移拒绝',async()=>{
  const calls=[];
  const graph=graphFixture();
  graph.nodes[1].configJson=JSON.stringify({branchTime:strict});
  const expected={actorId:'viewer',space:'demo',graphId:'temperature',revision:'8',nodeId:'window',
    graphWrite:false,branchTime:strict,strictAvailable:true,
    inputs:sample.inputs.map(({from,to})=>({from,to,progress:'VERIFIED_MARKER'}))};
  const client=new WorkbenchApi({origin:'http://localhost',bearer:'X'.repeat(40),fetch:async(url,options)=>{
    calls.push(options.method);
    if(url.endsWith('/operator-access'))return Response.json({actorId:'viewer',spaceId:'demo',
      graphWrite:expected.graphWrite,upload:false,manage:false});
    const data={graphId:'temperature',revision:'8',analysis:analysis(graph)};
    if(url.endsWith('/plan-preview')){
      const body=JSON.parse(options.body);
      assert.deepEqual(JSON.parse(body.graphJson),graph);
      return Response.json({...data,saveId:body.saveId,inputFingerprint:graph.nodes[0].packageDigest});
    }
    assert.ok(url.endsWith('/graphs/temperature'));
    return Response.json({...data,title:'窗口',graphJson:JSON.stringify(graph),editorStateJson:'{}'});
  }});
  assert.equal((await readback(client,expected)).previewed,false);
  assert.deepEqual(calls.splice(0),['GET','GET','GET']);
  expected.graphWrite=true;
  assert.equal((await readback(client,expected)).previewed,true);
  assert.deepEqual(calls,['GET','GET','POST','GET']);
  await assert.rejects(readback(client,{...expected,revision:'7'}));
  await assert.rejects(readback(client,{...expected,strictAvailable:false}));
});
