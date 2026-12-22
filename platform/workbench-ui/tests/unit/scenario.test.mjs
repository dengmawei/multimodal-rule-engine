import test from 'node:test';
import assert from 'node:assert/strict';
import {draftReceipt,draftRequest,scenarioDirectory,templateSource} from '../../src/api/scenario-api.js';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {readRoute,routeSearch} from '../../src/shell/routes.js';

const source = {templateId:'pump',templateRevision:'9007199254740993'};
const target = {scenario:'pump',templateRevision:source.templateRevision};
const copy = {graphId:'from',revision:'7'};
const version = {revision:source.templateRevision,inputs:[],parameters:[],outputs:[]};
const item = {templateId:'pump',name:'泵',state:'DISABLED',currentRevision:version.revision,revisions:[version]};

test('场景地址绑定完整的模板和另存身份，不能携带授权或静默降级为其他版本',()=>{
  const fields = {...target,copyFrom:'from',copyRevision:'7'};
  assert.deepEqual(readRoute(routeSearch('s','scenarios',{...fields,graphWrite:true})),
    {space:'s',view:'scenarios',...fields});
  for(const query of ['scenario=pump','templateRevision=1','scenario=pump&templateRevision=01',
    'copyFrom=from&copyRevision=7','scenario=pump&templateRevision=2&copyFrom=from','graphWrite=true'])
    assert.throws(()=>readRoute('?space=s&view=scenarios&'+query));
});

test('停用保留原修订，拒绝跨空间、重复身份、未知状态、目录漂移与声明夹带权限',()=>{
  const parse = (items,spaceId='s')=>scenarioDirectory({spaceId,items},'s');
  assert.deepEqual(parse([item]),[item]);
  assert.throws(()=>parse([item],'other'));
  assert.throws(()=>parse([item,item]));
  for(const change of [{state:'MISSING'},{currentRevision:'0'},{revisions:[version,version]},
    {revisions:[{...version,revision:1}]},{revisions:[{...version,graphWrite:true}]},
    {revisions:[{...version,inputs:[{id:'i',type:'FLOAT64',label:'温度',requirement:'必填',token:'X'}]}]}])
    assert.throws(()=>parse([{...item,...change}]));
  assert.throws(()=>templateSource({...source,manage:true}));
});

test('另存只发固定来源，回执必须指向新规则和原请求',()=>{
  const ref = {...copy,graphWrite:true};
  const input = draftRequest('request',' 副本 ',{...source,token:'X',manage:true},ref);
  ref.revision='8';
  assert.deepEqual(input,{requestId:'request',title:'副本',...source,copyFrom:copy});
  const row = {spaceId:'s',requestId:'request',...source,copyFrom:copy,graphId:'new',resultRevision:'0'};
  assert.equal(draftReceipt(row,'s',input),row);
  for(const change of [{requestId:'other'},{graphId:'from'},{spaceId:'x'},{templateRevision:'1'},
    {templateId:'other'},{copyFrom:null},{copyFrom:ref},{resultRevision:0},{graphWrite:true}])
    assert.throws(()=>draftReceipt({...row,...change},'s',input));
});

test('来源仅取自服务回读，拒绝错版安装，恢复暂存不从本地授予来源',async()=>{
  const server = {graphId:'new',revision:'0',templateSource:source,title:'新规则',editor:{},graph:{nodes:[],edges:[]}};
  const editor = new GraphEditor({get:async()=>server},()=>{},()=>'request');
  await editor.load('new',{target:{...source,templateRevision:'1',revision:'0'}});
  assert.equal(editor.state.error,'GRAPH_TARGET_STALE');
  assert.equal(editor.state.draft,null);
  await editor.load('new',{target:{...source,revision:'0'}});
  assert.deepEqual(editor.state.templateSource,source);
  assert.ok(!JSON.stringify(editor.input(editor.state.draft)).includes('templateId'));
  await editor.restoreLocal({draft:{...editor.state.draft,templateSource:{templateId:'spoof'}},localRevision:1});
  assert.deepEqual(editor.state.templateSource,source);
});
