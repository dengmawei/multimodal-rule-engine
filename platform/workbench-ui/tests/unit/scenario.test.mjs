import test from 'node:test';
import assert from 'node:assert/strict';
import {draftReceipt,draftRequest,scenarioDirectory,templateSource,inRange,ScenarioApi} from '../../src/api/scenario-api.js';
import {reviewBlocker,templateDraftRequest,writeTemplateDraft,publishNewTemplate} from '../../src/graph/template-authoring.js';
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

test('可调范围只认固定修订整型声明，显式等于默认值仍为覆盖，拒绝重复、越界和非开放参数',()=>{
  const range={min:'-9223372036854775808',max:'9223372036854775807',nodeId:'associate',unit:'ms'};
  const param={id:'validFor',label:'时效',type:'INT64',defaultValue:'15000',constraint:'整数',range};
  const fixed={...version,parameters:[param]};
  const read=(p,canDisable=false)=>scenarioDirectory({spaceId:'s',items:[{...item,canDisable,
    revisions:[{...version,parameters:[p]}]}]},'s');
  read(param);
  const {range:ignored,...legacy}=param;
  read(legacy);
  assert.throws(()=>read(param,'true'));
  for(const invalid of [{...param,type:'STRING'},{...param,range:{...range,grant:true}},
    {...param,range:{...range,max:'14999'}},{...param,range:{...range,min:'-9223372036854775809'}}])
    assert.throws(()=>read(invalid));
  for(const n of [range.min,range.max,'9007199254740993','0'])assert.ok(inRange(range,n));
  for(const n of ['-0','01','1e3','9223372036854775808',1,'',null])assert.ok(!inRange(range,n));
  const entry={id:'validFor',value:'15000'};
  const request=(items,v=fixed,from=null)=>draftRequest('id','实例',source,from,items,v);
  assert.deepEqual(request([{...entry,token:'fake'}]).overrides,[entry]);
  const input=request([entry]);
  const receipt={...source,spaceId:'s',requestId:'id',graphId:'new',resultRevision:'0',copyFrom:null};
  assert.throws(()=>draftReceipt(receipt,'s',input));
  for(const overrides of [[],[{...entry,value:'1'}],[{...entry,id:'x'}],[{...entry,grant:true}]])
    assert.throws(()=>draftReceipt({...receipt,overrides},'s',input));
  draftReceipt({...receipt,overrides:[entry]},'s',input);
  for(const rows of [[entry,entry],[{...entry,id:'secret'}],[{...entry,value:'1.2'}]])assert.throws(()=>request(rows));
  assert.throws(()=>request([entry],{...fixed,revision:'1'}));
  assert.throws(()=>request([entry],{...fixed,parameters:[legacy]}));
  assert.throws(()=>request([entry],fixed,copy));
});

test('停用正文不带权限，回执错空间、错修订和非停用状态不得确认',async()=>{
  const input={templateId:'pump',currentRevision:'2',requestId:'disable'};
  const row={...input,spaceId:'s',state:'DISABLED'};
  let returned=row, sent;
  const api=new ScenarioApi({call:(_path,_method,body)=>{sent=body;return returned;},
    checked:async(value,parse)=>parse(value)},'s');
  await api.disable({...input,canDisable:true},false);
  assert.deepEqual(sent,{requestId:'disable',currentRevision:'2'});
  for(const patch of [{spaceId:'other'},{requestId:'x'},{templateId:'x'},{currentRevision:'1'},{state:'ACTIVE'}]){
    returned={...row,...patch};
    await assert.rejects(api.disable(input,true));
  }
});

const targetGraph={spaceId:'s',graphId:'g',graphRevision:'3',planFingerprint:'sha256:'+'a'.repeat(64)};
const trial={...targetGraph,scope:'WHOLE_GRAPH',execution:'SUCCEEDED',coverage:'COMPLETE',assertions:'PASSED',
  isolation:'SIMULATED_ONLY',reportId:'trial'};
const review={...targetGraph,validation:'VALID',trial,canCreate:true,sanitized:true,rebuildable:true,
  reviewId:'review',inputs:[],parameters:[],outputs:[]};

test('模板另存不接受旧版、单节点、仅执行成功或未脱敏的证据',()=>{
  assert.equal(reviewBlocker(review,targetGraph),'');
  const reject=row=>assert.throws(()=>templateDraftRequest('write','模板',targetGraph,row));
  for(const change of [{trial:null},{canCreate:false},{validation:'PARTIAL'},{sanitized:false},{rebuildable:false},
    {graphRevision:'2'},{runtime:'old'},{inputs:[{id:'x',token:'test'}]}])reject({...review,...change});
  for(const change of [{graphId:'other'},{spaceId:'cross'},{graphRevision:'2'},{planFingerprint:'other'},
    {execution:'FAILED'},{assertions:'NONE'},{assertions:'FAILED'},{coverage:'PARTIAL'},{scope:'NODE'},
    {isolation:'UNKNOWN'},{reportId:''},{samples:[]}])reject({...review,trial:{...trial,...change}});
});

test('模板草稿写入只引用原审阅与报告，已发布或错计划的查证回执不能确认',async()=>{
  const input=templateDraftRequest('write',' 模板 ',{...targetGraph,configJson:'private'},review);
  assert.deepEqual(input,{requestId:'write',name:'模板',graphId:'g',graphRevision:'3',
    planFingerprint:targetGraph.planFingerprint,reviewId:'review',reportId:'trial'});
  const row={...targetGraph,requestId:'write',reviewId:'review',reportId:'trial',templateId:'new',revision:'0',state:'DRAFT'};
  const check=change=>writeTemplateDraft({call:()=>({...row,...change}),checked:async(v,f)=>f(v)},'s',input,true);
  assert.deepEqual(await check({}),row);
  for(const patch of [{spaceId:'x'},{planFingerprint:'bad'},{state:'ACTIVE'},{reportId:'x'},{reviewId:'x'},
    {requestId:'x'},{revision:0},{revision:'1'},{manage:true}])await assert.rejects(check(patch));
});

test('新模板只发布已确认的本空间 R0，未知结果仅查同一命令与 R1',async()=>{
  const draft={spaceId:'s',templateId:'new',revision:'0',state:'DRAFT'};
  const row={spaceId:'s',requestId:'publish',templateId:'new',revision:'1',state:'ACTIVE'};
  const calls=[];
  const run=async(source,checking,patch={})=>publishNewTemplate({
    call(...args){calls.push(args);return {...row,...patch};},checked:(data,validate)=>validate(data)
  },'s',source,'publish',checking);
  for(const change of [{spaceId:'x'},{revision:'1'},{state:'ACTIVE'},{templateId:'../bad'}])
    await assert.rejects(run({...draft,...change},false));
  assert.equal(calls.length,0);
  assert.deepEqual(await run(draft,false),row);
  assert.deepEqual(await run(draft,true),row);
  assert.deepEqual(calls,[
    ['/api/workbench/spaces/s/scenario-template-drafts/new/publish','POST',
      {requestId:'publish',templateId:'new',currentRevision:'0'}],
    ['/api/workbench/spaces/s/scenario-publish-requests/publish']
  ]);
  for(const patch of [{spaceId:'x'},{requestId:'wrong'},{templateId:'x'},{revision:'2'},{state:'DRAFT'},{extra:true}])
    await assert.rejects(run(draft,true,patch));
});
