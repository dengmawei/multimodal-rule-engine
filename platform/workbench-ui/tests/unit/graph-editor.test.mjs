import test from 'node:test';
import assert from 'node:assert/strict';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {configForPage} from '../../src/graph/configuration-wire.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
import {GraphApi} from '../../src/api/graph-api.js';

function fixture(api={}){
  let serial=0;
  const editor=new GraphEditor(api,()=>{},()=>`request-${++serial}`);
  editor.install({graphId:'graph',revision:'0',title:'初始',graph:{nodes:[],edges:[],terminals:[]},editor:{},analysis:null});
  return editor;
}
function deferred(){
  let resolve;
  const promise=new Promise(done=>resolve=done);
  return {promise,resolve};
}

test('a late plan never replaces diagnostics for a newer edit',async()=>{
  const request=deferred();
  const editor=fixture({preview:()=>request.promise});
  const running=editor.preview();
  editor.edit({title:'更新'});
  request.resolve({analysis:{status:'VALID'}});
  await running;
  assert.equal(editor.state.analysis,null);
  assert.equal(editor.state.analysisCurrent,false);
  assert.equal(editor.state.analyzing,false);
});

test('an original save advances only the base revision after a newer edit',async()=>{
  const request=deferred(),submissions=[];
  const editor=fixture({save:(graph,input)=>{submissions.push(input);return request.promise;},
    querySave:async id=>({saveId:id,phase:'COMMITTED',resultRevision:'1'})});
  editor.edit({title:'提交时'});
  const saving=editor.save();
  editor.edit({title:'进行中的修改'});
  request.resolve({phase:'PREPARING'});
  await saving;
  await editor.recoverSave('query');
  assert.equal(submissions.length,1);
  assert.equal(submissions[0].title,'提交时');
  assert.equal(editor.state.draft.title,'进行中的修改');
  assert.equal(editor.state.draft.revision,'1');
  assert.equal(editor.state.dirty,true);
  assert.equal(editor.state.analysisCurrent,false);
});

test('a confirmed configuration rejection after an unknown result preserves local edits and clears the pending save',async()=>{
  const submitted=[];
  const editor=fixture({save:async (graph,input)=>{
    submitted.push(input);
    throw new Error('GRAPH_RESULT_UNKNOWN');
  },querySave:async (id,operation)=>{
    assert.equal(id,submitted[0].saveId);
    assert.equal(operation.input,submitted[0]);
    throw Object.assign(new Error('GRAPH_CONFIGURATION_NOT_ADMITTED'),{status:422,code:'GRAPH_CONFIGURATION_NOT_ADMITTED'});
  }});
  editor.edit({title:'提交时'});
  await editor.save();
  editor.edit({title:'需要修复的本地编辑'});
  await editor.recoverSave('submit');
  await editor.recoverSave('cancel');
  await editor.recoverSave('resume');
  assert.equal(submitted.length,1);
  assert.equal(editor.state.saving.input,submitted[0]);
  await editor.recoverSave('query');
  assert.equal(editor.state.saving,null);
  assert.equal(editor.state.receipt,null);
  assert.equal(editor.state.error,'GRAPH_CONFIGURATION_NOT_ADMITTED');
  assert.equal(editor.state.draft.revision,'0');
  assert.equal(editor.state.draft.title,'需要修复的本地编辑');
  assert.equal(editor.state.dirty,true);
});

test('the page bridge retains supported decimals and refuses overwritten or rounded configuration',()=>{
  assert.deepEqual(configForPage('{"decimal":0.01,"large":"9223372036854775807"}'),
    {decimal:0.01,large:'9223372036854775807'});
  assert.throws(()=>configForPage('{"precision":0.0000000000000000000000000000000000000011e-300}'),/CONFIG_EXACT_JSON_REQUIRED/);
  assert.throws(()=>configForPage('{"large":9223372036854775807}'),/CONFIG_EXACT_JSON_REQUIRED/);
  assert.throws(()=>configForPage('{"nested":{"role":1,"rol\\u0065":2}}'),/CONFIG_DUPLICATE_FIELD/);
});

test('a save query rejects an operation ID different from the already confirmed responsibility',async()=>{
  const reply={operationId:'different',saveId:'save',graphId:'graph',expectedRevision:'1',phase:'COMMITTED',
    resultRevision:'2',reason:null,waitingCode:null,analysisState:'VALID'};
  const client=new WorkbenchApi({origin:'http://localhost:8100',bearer:'X'.repeat(32),
    fetch:async()=>new Response(JSON.stringify(reply))});
  const graphs=new GraphApi(client,'space');
  await assert.rejects(graphs.querySave('save',{graphId:'graph',revision:'1',operationId:'original'}),/RESPONSE_INVALID/);
});

test('an HTML gateway timeout retains the save identity and a newer local edit',async()=>{
  const paths=[];
  const snapshot={graphId:'graph',revision:'1',title:'提交时',graphJson:'{"nodes":[],"edges":[]}',
    editorStateJson:'{}',analysis:{status:'PARTIAL',diagnostics:[]}};
  const client=new WorkbenchApi({origin:'http://localhost:8100',bearer:'X'.repeat(32),
    fetch:async(url,request)=>{
      const path=new URL(url).pathname;
      paths.push({path,method:request.method});
      if(path.endsWith('/saves'))return new Response('<html>504 Gateway Time-out</html>',{status:504});
      if(path.endsWith('/graph-save-requests/request-1'))return Response.json({operationId:'op',saveId:'request-1',
        graphId:'graph',expectedRevision:'0',phase:'COMMITTED',resultRevision:'1',reason:null,waitingCode:null,analysisState:'PARTIAL'});
      return Response.json(snapshot);
    }});
  const editor=fixture(new GraphApi(client,'space'));
  editor.edit({title:'提交时'});
  await editor.save();

  assert.equal(editor.state.error,'RESULT_UNKNOWN');
  assert.equal(editor.state.saving.input.saveId,'request-1');
  editor.edit({title:'后续本地修改'});
  await editor.recoverSave('query');

  assert.deepEqual(paths.map(row=>row.method),['POST','GET']);
  assert.equal(editor.state.draft.revision,'1');
  assert.equal(editor.state.draft.title,'后续本地修改');
  assert.equal(editor.state.dirty,true);
});

test('graph timeouts cover the configured planning ceiling and leave time for save coordination',async()=>{
  const calls=[];
  const graphs=new GraphApi({call:async(path,method,body,signal,options)=>{calls.push(options.timeoutMillis);},
    checked:work=>work},'space');
  const input={saveId:'request-1',expectedRevision:'0'};
  await graphs.preview('graph',input);
  await graphs.save('graph',input);
  await graphs.advanceSave('request-1',{graphId:'graph',revision:'0'},'resume');

  assert.deepEqual(calls,[85_000,110_000,60_000]);
});

test('移动节点与规划服务暂时失效均不能抹掉上次的已验证端口',async()=>{
  const editor=fixture({preview:async()=>({analysis:{status:'FAILED'}})});
  const analysis={status:'VALID',nodes:[{nodeId:'a',ports:[{portId:'out'}]}]};
  editor.install({...editor.state.draft,analysis});
  editor.edit({editor:{positions:{a:{x:5,y:10}}}});
  await editor.preview();
  assert.equal(editor.state.analysis,analysis);
  assert.equal(editor.state.error,'PREVIEW_UNAVAILABLE');
  editor.edit({graph:{nodes:[],edges:[]}});
  assert.equal(editor.state.analysisCurrent,false);
});
