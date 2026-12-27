import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir} from 'node:fs/promises';

const evidence=process.env.PRESSURE_EVIDENCE;
const pluginOrigin='http://127.0.0.1:55999';
const items=['压力读数','同泵配对','机组统计'].map((displayName,i)=>({
  displayName,operationId:'install-'+i,packageId:['pressure','pair','stats'][i],packageVersion:'1.0.0',
  catalogGeneration:'7',operatorType:'pump.'+['pressure','pair','stats'][i],
  packageDigest:'sha256:'+String(i+1).repeat(64),selection:'LISTED',state:'AVAILABLE'
}));
items.push({...items[2],displayName:'结果输出',operationId:'install-3',packageId:'gewu-result-output',
  operatorType:'gewu.result.publish',packageDigest:'sha256:'+'4'.repeat(64)});
const binding=(nodeId,i,config={})=>({
  nodeId,packageDigest:items[i].packageDigest,catalogGeneration:'7',
  operatorType:items[i].operatorType,configJson:JSON.stringify(config)
});
const input=(portId,kind,path,type,unit=null)=>({direction:'INPUT',portId,
  guidance:{min:1,max:1,kinds:[kind],requirements:[{path,type,unit,nullable:false}],checks:[]}});
function output(portId,kind,path,type,unit,match){
  return {direction:'OUTPUT',portId,fields:[{path,type,unit}],
    guidance:{min:0,max:1,kinds:[kind],requirements:[],checks:[
      ['pair','inlet'],['pair','outlet'],['group','rows']
    ].map(([nodeId,id])=>({nodeId,portId:id,code:match.includes(id)?'MATCH':'EVENT_INCOMPATIBLE',
      fieldPath:match.includes(id)?null:id==='rows'?'members':'pressure'}))}};
}
// 独立设计的双输入样本。服务回执固定，不调用前端判定生成预期。
function analysis(graph,profiles){
  const ports={
    in:[output('reading','INPUT','pressure','DECIMAL','MPa',['inlet','outlet'])],
    out:[output('reading','INPUT','pressure','DECIMAL','MPa',['inlet','outlet'])],
    pair:[input('inlet','INPUT','pressure','DECIMAL(8,2)','MPa'),input('outlet','INPUT','pressure','DECIMAL(8,2)','MPa'),
      output('difference','ROW','delta','DECIMAL','MPa',[]),output('paired','COLLECTION','members','ARRAY',null,['rows'])],
    group:[input('rows','COLLECTION','members','OBJECT[]')]
  };
  ports.pair[2].fields[0].outputSpec={type:'DECIMAL:8:2'};
  if(profiles){
    ports.pair[2].publicationProfiles=profiles;
    ports.pair[2].guidance.max=3;
    for(const row of graph.nodes.filter(n=>n.operatorType==='gewu.result.publish'))
      ports[row.nodeId]=[input('result','ROW','delta','DECIMAL(8,2)','MPa')];
  }
  ports.publish=[input('result','ROW','delta','DECIMAL(8,2)','MPa')];
  // 空配置尚无输入契约，上游仍可用于首次映射。
  const resolved=graph.nodes.filter(n=>n.nodeId!=='publish'||JSON.parse(n.configJson).target);
  const diagnostics=graph.nodes.some(n=>n.nodeId==='publish')
    ?[{severity:'ERROR',nodeId:'pair',code:'NODE_EXECUTION_EVIDENCE_REQUIRED'}]:[];
  return {status:diagnostics.length?'INVALID':'PARTIAL',diagnostics,nodes:resolved.map(node=>({...node,validationAttempt:'check',
    normalizedConfigJson:node.configJson,ports:ports[node.nodeId]}))};
}
let vite,origin;
test.beforeAll(async()=>{
  if(evidence)await mkdir(evidence,{recursive:true});
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://localhost:'+vite.httpServer.address().port;
});
test.afterAll(async()=>{await vite?.close();});
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const node=(page,id)=>page.locator('[data-node-id="'+id+'"]');
const port=(page,id,name)=>button(node(page,id),name);
async function capture(page,name){
  if(evidence)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}

async function setup(page){
  const graphId='pressure',title='P001 进出口压差与机组统计';
  const state={revision:'7',graph:{nodes:[binding('in',0,{point:'inlet'}),binding('out',0,{point:'outlet'}),
    binding('pair',1),binding('group',2)],edges:[]},editor:{positions:{
      in:{x:26,y:42},out:{x:26,y:224},pair:{x:287,y:70},group:{x:548,y:186}
    }}};
  const sessions=new Map();
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin}}));
  await page.route(origin+'/api/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    if(request.headers().authorization!=='Bearer '+'T'.repeat(40))return send({code:'UNAUTHENTICATED'},401);
    const body=request.postDataJSON();
    if(path.endsWith('/operator-access'))return send({actorId:'editor',spaceId:'plant',graphWrite:true,manage:false,upload:false});
    if(path.endsWith('/catalog'))return send({items,nextAfter:null});
    if(path.endsWith('/plant/output-targets'))return state.refused?send({code:'FORBIDDEN'},403):send(state.targets??[]);
    if(path.endsWith('/graph-directory'))return send({items:[{graphId,title,revision:state.revision,analysisState:'PARTIAL'}],nextAfter:null});
    if(path.endsWith('/graphs/pressure'))return send({graphId,title,revision:state.revision,
      graphJson:JSON.stringify(state.graph),editorStateJson:JSON.stringify(state.editor),analysis:state.savedAnalysis??analysis(state.graph,state.profiles)});
    if(path.endsWith('/plan-preview'))return send({graphId,revision:body.expectedRevision,saveId:body.saveId,
      inputFingerprint:items[0].packageDigest,analysis:state.savedAnalysis??analysis(JSON.parse(body.graphJson),state.profiles)});
    if(path.endsWith('/saves')){
      state.editor=JSON.parse(body.editorStateJson);
      state.graph=JSON.parse(body.graphJson);
      state.revision=String(Number(state.revision)+1);
      return send({graphId,operationId:'saved',saveId:body.saveId,expectedRevision:body.expectedRevision,
        resultRevision:state.revision,phase:'COMMITTED',analysisState:'PARTIAL',reason:null,waitingCode:null});
    }
    if(path.endsWith('/descriptor')){
      const {packageId,packageVersion,operatorType}=items.find(i=>i.packageDigest===path.split('/').at(-2));
      return send({packageId,packageVersion,operatorType,packageFormatVersion:'1.1-candidate',
        compatibility:{frontendBridgeMajor:1,javaRelease:17,backendSdkMajor:1,contractProfile:'wp01-candidate-1'},
        frontend:{mode:'iframe',entry:'frontend/index.html',previewContextProfile:'PACKAGE_PREVIEW_V1',requestedCapabilities:['config.validate']}});
    }
    if(path.endsWith('/preview-sessions')){
      const sessionId='preview-'+(sessions.size+1);
      const session={...body,expectedGeneration:undefined,sessionId,nodeId:'preview',spaceId:'plant',pageInstanceId:sessionId,
        catalogGeneration:body.expectedGeneration,deadlineMillis:String(Date.now()+120000),sessionRevision:'1',phase:'ACTIVE',
        resourceAccess:'READY',readOnly:false,contextKind:'PACKAGE_PREVIEW',persistedGraphRevision:null,resourceBase:pluginOrigin+'/plugin/t06/fixture/'};
      sessions.set(sessionId,session);
      return send(session);
    }
    if(path.includes('/preview-sessions/')){
      const session=sessions.get(path.split('/')[6]);
      const {pageInstanceId,sessionId,packageDigest}=session;
      if(path.endsWith('/configuration-schema'))return send({sessionId,pageInstanceId,packageDigest,
        schemaJson:JSON.stringify({type:'object',properties:{valueField:{title:'出口压力字段',type:'string'}},required:['valueField']})});
      if(path.endsWith('/configuration-checks'))return send({...body,configJson:undefined,sessionId,configDigest:packageDigest,
        profile:'wp01-preview-schema-1',status:'VALID',keyword:'',instancePointer:'',schemaPointer:''});
      if(path.endsWith('/close'))Object.assign(session,{phase:'CLOSED',resourceAccess:'CLOSED',resourceBase:null,sessionRevision:'2'});
      return send(session);
    }
    if(path.endsWith('/attempts'))return send({items:[],nextAfter:null});
    return send({code:'NOT_FOUND'},404);
  });
  return state;
}
async function open(page,nodeCount=4){
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill('T'.repeat(40));
  await button(page,'连接工作台').click();
  await button(page,'规则编排').click();
  await page.locator('.rule-row').click();
  await expect(page.getByTestId('graph-node')).toHaveCount(nodeCount);
}

test('随发布建点清单在保存、重开与目录改版时复核',async({page})=>{
  await page.setViewportSize({width:1440,height:1200});
  const state=await setup(page);
  state.graph.nodes[3]=binding('publish',3);
  state.editor.positions.publish=state.editor.positions.group;
  state.graph.edges=[{edgeId:'pipe',from:{nodeId:'pair',portId:'difference'},to:{nodeId:'publish',portId:'result'}}];
  state.savedAnalysis=analysis(state.graph);
  const field=state.savedAnalysis.nodes.find(n=>n.nodeId==='pair').ports[2].fields[0];
  field.type='FLOAT64';
  delete field.outputSpec;
  const spec={type:'FLOAT64',unit:'MPa'};
  const point={assetId:'P001',businessPointId:'P001.in'};
  state.targets=[{spaceId:'plant',id:'pressurePoint',objectId:'P001',kind:'POINT',bindingRevision:'2',fields:{delta:spec},
    pointScope:{pointCode:'dp',members:[{assetId:'P001',businessPointId:'P001.dp',inputs:[{point,kind:'VALUE',role:'inlet'}]}]}}];
  let revision='9';
  const inlet={...spec,templatePointId:'pump.in',pointCode:'in',name:'入口压力'};
  const requests=[];
  page.on('request',req=>{if(req.url().includes('/assets')&&req.method()!=='GET')requests.push(req.url());});
  await page.route('**/plant/assets',route=>route.fulfill({json:{spaceId:'plant',directoryRevision:revision,writable:true,
    templates:[{templateId:'pump',revision:'1',points:[inlet]}],versions:[{templateId:'pump',revision:'1',pointCount:1,allowExtensions:true}],
    inheritedRevisions:{P001:'1'},groups:[],assets:[{assetId:'P001',revision:'2',templateId:'pump',points:[{...inlet,...point}]}]}}));
  await open(page);
  const panel=page.getByRole('dialog',{name:'配置结果输出'});
  await button(node(page,'publish'),'配置').click();
  await panel.getByLabel('规则版本').fill('v1');
  await panel.getByLabel('授权目标').selectOption('pressurePoint');
  await expect(button(panel,'应用到草稿')).toBeDisabled();
  await button(panel,'确认随发布建点 1 个').click();
  await expect(panel).toContainText('拟新建 1');
  await expect(panel.getByRole('alert')).toHaveCount(0);
  await expect(button(panel,'应用到草稿')).toBeEnabled();
  await button(panel,'应用到草稿').click();
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 8');
  expect(state.editor.pointIntents.publish).toEqual({target:'pressurePoint',bindingRevision:'2',scopeRevision:'9',
    create:['P001'],excluded:[]});
  expect(state.graph.nodes[3].configJson).not.toContain('P001');
  await open(page);
  await button(node(page,'publish'),'配置').click();
  await expect(panel).toContainText('拟新建 1');
  if(evidence)await panel.screenshot({path:evidence+'/point-intent.png'});
  revision='10';
  await button(panel,'刷新目标').click();
  await expect(panel).toContainText('修订已变');
  await expect(button(panel,'应用到草稿')).toBeDisabled();
  expect(requests).toEqual([]);
});

async function savedPressure(page){
  await page.setViewportSize({width:1440,height:900});
  const state=await setup(page);
  const input={assetId:'P001',businessPointId:'P001.inlet'};
  const point={assetId:'P001',businessPointId:'P001.dp'};
  const spec={type:'FLOAT64',unit:'MPa'};
  const planFingerprint=items[0].packageDigest;
  const field={name:'dp',source:'delta',spec};
  const target={spaceId:'plant',id:'dp',objectId:'P001',kind:'POINT',bindingRevision:'2',fields:{dp:spec},
    pointScope:{pointCode:'dp',members:[{...point,inputs:[{point:input,kind:'TRIGGER',role:'inlet'}]}]}};
  state.targets=[target];
  state.graph.nodes[0].operatorType='asset.input';
  state.graph.nodes[3]=binding('publish',3,{kind:'POINT',target:'dp',bindingRevision:'2',sourceNode:'pair',
    sourcePort:'difference',ruleVersion:'v1',structure:'ROW',fields:[field],publish:'EVERY_RESULT'});
  state.graph.edges=[{edgeId:'read',from:{nodeId:'in',portId:'reading'},to:{nodeId:'pair',portId:'inlet'}},
    {edgeId:'write',from:{nodeId:'pair',portId:'difference'},to:{nodeId:'publish',portId:'result'}}];
  state.editor.positions.publish=state.editor.positions.group;
  state.editor.pointIntents={publish:{target:'dp',bindingRevision:'2',scopeRevision:'9',create:['P001'],excluded:[]}};
  state.savedAnalysis={...analysis(state.graph),status:'VALID',diagnostics:[],plan:{planFingerprint,
    graphFingerprint:planFingerprint,planningInputFingerprint:planFingerprint,stages:[],exchanges:[]}};
  state.savedAnalysis.nodes.find(n=>n.nodeId==='pair').ports[2].fields[0].outputSpec=spec;
  const inlet={...spec,templatePointId:'pump.inlet',pointCode:'inlet',name:'入口压力'};
  await page.route('**/plant/assets',route=>route.fulfill({json:{spaceId:'plant',directoryRevision:'9',writable:true,
    templates:[{templateId:'pump',revision:'1',points:[inlet]}],versions:[{templateId:'pump',revision:'1',pointCount:1,allowExtensions:true}],
    inheritedRevisions:{P001:'1'},groups:[],assets:[{assetId:'P001',revision:'2',templateId:'pump',points:[{...inlet,...input}]}]}}));
  let scenario='cycle',calls=0;
  await page.route('**/revisions/7/point-inputs',route=>route.fulfill({json:{spaceId:'plant',graphId:'pressure',
    revision:'7',planFingerprint,inputs:[{nodeId:'in',portId:'reading',...input,
      businessPointId:scenario==='wrong'?'other':input.businessPointId}]}}));
  await page.route('**/assets/point-preflight',route=>{
    calls++;
    const body=route.request().postDataJSON();
    expect(body.writes).toMatchObject([{point,create:true,nodeId:'publish',inputs:[{point:input,kind:'TRIGGER'}]}]);
    if(scenario==='offline')return route.fulfill({status:503,json:{code:'RESULT_UNKNOWN'}});
    if(scenario==='denied')return route.fulfill({status:403,json:{code:'FORBIDDEN'}});
    const edge={from:input,to:point,kind:'TRIGGER',role:'inlet',graphId:'pressure',graphRevision:'7',
      nodeId:'publish',field:'dp',bindingRevision:'2',phase:'CANDIDATE'};
    const loop=[edge,{...edge,from:point,to:input,kind:'VALUE',phase:'BOUND',graphId:'supply'}];
    const issues={cycle:['DEPENDENCY_CYCLE'],unbound:['UNBOUND_INPUT'],occupied:['POINT_PRODUCER_CONFLICT']};
    return route.fulfill({json:{directoryRevision:'9',issues:issues[scenario]??[],
      cycle:scenario==='cycle'?loop:[],edges:scenario==='cycle'?loop:[edge]}});
  });
  return {state,planFingerprint,setScenario:value=>scenario=value,calls:()=>calls};
}

test('冻结修订复核实际点、触发回路、未决与独立分支',async({page})=>{
  const {setScenario,calls}=await savedPressure(page);
  await open(page);
  const run=button(page,'运行此修订'),panel=page.getByRole('region',{name:'虚拟点预检'});
  const check=button(panel,'核对写权与依赖');
  await expect(run).toBeDisabled();
  await check.click();
  await expect(panel).toContainText('触发回路');
  await expect(panel).toContainText('P001.inlet');
  await expect(run).toBeDisabled();
  if(evidence)await panel.screenshot({path:evidence+'/point-cycle.png'});
  setScenario('wrong');
  await check.click();
  await expect(panel).toContainText('实际输入与冻结计划不一致');
  expect(calls()).toBe(1);
  setScenario('clear');
  await check.click();
  await expect(panel).toContainText('预检通过');
  await expect(run).toBeEnabled();
  setScenario('offline');
  await check.click();
  await expect(panel).toContainText('状态未知');
  await expect(run).toBeDisabled();
  await expect(panel).not.toContainText('P001.inlet');
});

test('虚拟点回路与撤权定位当前输出，修复后以本次预检为准',async({page})=>{
  const {setScenario}=await savedPressure(page);
  await open(page);
  const panel=page.getByRole('region',{name:'虚拟点预检'});
  const check=button(panel,'核对写权与依赖');
  const run=button(page,'运行此修订');
  await check.click();
  await expect(panel).toContainText('触发回路');
  await button(panel,'定位 publish / dp').click();
  await expect(node(page,'publish')).toHaveClass(/graph-node-selected/);
  await expect(run).toBeDisabled();
  setScenario('denied');
  await check.click();
  await expect(panel).toContainText('没有测点预检权限');
  await expect(panel).not.toContainText('P001.inlet');
  await expect(run).toBeDisabled();
  if(evidence)await panel.screenshot({path:evidence+'/point-denied.png'});
  await button(panel,'定位输出 publish').click();
  await expect(node(page,'publish')).toHaveClass(/graph-node-selected/);
  setScenario('clear');
  await check.click();
  await expect(panel).toContainText('预检通过');
  await expect(run).toBeEnabled();
  if(evidence)await panel.screenshot({path:evidence+'/point-rechecked.png'});
});

test('压差发布与启动分离，未绑、争用、未就绪均阻断，刷新后只查原启动',async({page})=>{
  test.setTimeout(60000);
  const {state,setScenario,planFingerprint}=await savedPressure(page);
  const expected={graphId:'pressure',graphRevision:'7',planFingerprint};
  const row={graphId:'pressure',controlRevision:'0',ownerEpoch:'0',actions:[],instance:'IDLE',published:null,run:null};
  const writes=[],reads=[],checks=[];
  let verdict='PUBLISHABLE';
  const evidence=process.env.ADMISSION_EVIDENCE;
  const shot=async(part,name)=>{if(evidence)await part.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});};
  await page.route('**/point-rules/pressure',r=>r.fulfill({json:row}));
  await page.route('**/sample-starts/admission/*',route=>{
    const req=route.request(),phase=req.url().split('/').at(-1);
    checks.push(phase);
    expect(req.postDataJSON()).toEqual(expected);
    return route.fulfill({json:{...expected,phase,decision:{code:verdict,nodeIds:[],added:[],removed:[],
      missing:[],bindingChanges:[],trafficWarning:true}}});
  });
  await page.route('**/point-rules/pressure/commands**',route=>{
    const req=route.request();
    if(req.method()==='POST'){
      const body=req.postDataJSON();
      writes.push(body);
      expect(body).toMatchObject({...expected,controlRevision:row.controlRevision});
      if(body.action==='START')return route.abort();
      expect(body.action).toBe('PUBLISH');
      row.controlRevision='1';
      row.published={id:'release',groupId:'G1',version:'v1',members:['P001'],targets:['dp R2'],changes:[],
        graphRevision:'7',snapshotRevision:'9',planFingerprint};
      return route.fulfill({json:{...body,phase:'CONFIRMED',revision:'1',instance:'IDLE',effectiveOperation:null}});
    }
    reads.push(req.url().split('/').at(-1));
    if(reads.length===1)return route.fulfill({json:{...writes[1],phase:'PENDING'},status:202});
    if(reads.length===2)return route.fulfill({json:{code:'SCOPE_DENIED'},status:403});
    Object.assign(row,{instance:'RUNNING',run:{...row.published,id:'run'},operationId:'run',controlRevision:'2',
      ownerEpoch:'1',reason:'等待上游供压规则的首个有效值'});
    return route.fulfill({json:{...writes[1],phase:'CONFIRMED',revision:'2',instance:'RUNNING',effectiveOperation:'run'}});
  });
  await open(page);
  const panel=page.getByTestId('point-versions'),dialog=page.getByRole('dialog');
  const preflight=page.getByRole('region',{name:'虚拟点预检'});
  const click=name=>button(page,name).click();
  for(const [scenario,reason] of [['unbound','输入点尚未绑定'],['occupied','已有写入来源或预留']]){
    setScenario(scenario);
    await click('核对写权与依赖');
    await expect(preflight).toContainText(reason);
    await expect(button(page,'运行此修订')).toBeDisabled();
  }
  setScenario('clear');
  await click('核对写权与依赖');
  await click('运行此修订');
  await expect(panel).toContainText('运行实例 · 暂无');
  state.targets[0].bindingRevision='3';
  await click('发布此修订');
  await expect(panel).toContainText('未就绪');
  expect(checks).toEqual([]);
  state.targets[0].bindingRevision='2';
  await click('手动重试检查');
  await click('核对并发布');
  await expect(dialog).toContainText('发布不会启动');
  expect(writes).toHaveLength(0);
  await click('确认提交');
  await expect(dialog).toContainText('发布已确认');
  await click('关闭');
  await click('结束核对');
  await expect(panel).toContainText('已发布 · v1');
  await expect(panel).toContainText('运行实例 · 暂无');
  await shot(panel,'published');
  verdict='UNBOUND_INPUT';
  await click('启动已发布版');
  await expect(panel).toContainText('输入点尚未绑定');
  await expect(button(page,'核对并启动')).toHaveCount(0);
  verdict='WAITING_CAPACITY';
  await click('手动重试检查');
  await expect(panel).toContainText('等待资源');
  await shot(panel,'capacity');
  expect(writes.map(w=>w.action)).toEqual(['PUBLISH']);
  verdict='STARTABLE';
  await click('手动重试检查');
  await click('核对并启动');
  await click('确认提交');
  await expect(dialog).toContainText('结果待核实');
  await open(page);
  await panel.locator('summary').click();
  await panel.getByRole('button',{name:/查看请求/}).click();
  await expect(dialog).toContainText(writes[1].requestId);
  await shot(dialog,'unconfirmed');
  for(let i=0;i<2;i++){
    await click('查证原请求');
    await expect(dialog).toContainText('结果待核实');
    await expect(button(page,'确认提交')).toHaveCount(0);
  }
  await click('查证原请求');
  await expect(dialog).toContainText('操作已确认');
  await click('关闭');
  await click('结束核对');
  await expect(panel).toContainText('等待上游供压规则的首个有效值');
  await shot(panel,'waiting');
  expect(checks).toEqual(['PUBLISH','START','START','START']);
  expect(writes.map(w=>w.action)).toEqual(['PUBLISH','START']);
  expect(reads).toEqual(Array(3).fill(writes[1].requestId));
});

test('双端口拖连与点击等价，集合误接定位，重开草稿后只恢复精确的原字段',async({page})=>{
  await page.setViewportSize({width:1600,height:960});
  const state=await setup(page);
  await open(page);
  const from=port(page,'in','输出 reading'),other=port(page,'out','输出 reading');
  const inlet=port(page,'pair','输入 inlet'),outlet=port(page,'pair','输入 outlet');
  const rows=port(page,'group','输入 rows');
  const fresh=()=>expect(page.getByTestId('graph-analysis-status')).toHaveText('待补充');
  const edges=page.getByTestId('graph-edge');
  await from.click();
  await expect(inlet).toHaveAttribute('data-match','compatible');
  await expect(outlet).toHaveAttribute('data-match','compatible');
  await expect(rows).toHaveAttribute('data-match','incompatible');
  await capture(page,'candidates');
  await rows.click();
  await expect(rows).toBeFocused();
  await expect(page.getByRole('alert')).toContainText('members');
  await expect(edges).toHaveCount(0);
  await capture(page,'rejected');
  await from.dragTo(inlet);
  await expect(edges).toHaveCount(1);
  await fresh();
  await other.click();
  await outlet.click();
  await expect(edges).toHaveCount(2);
  await fresh();
  await port(page,'pair','输出 difference').dragTo(rows);
  await expect(rows).toBeFocused();
  await expect(edges).toHaveCount(2);
  await port(page,'pair','输出 paired').dragTo(rows);
  await expect(edges).toHaveCount(3);
  await fresh();
  const pair=node(page,'pair');
  await button(pair,'配置').click();
  const picker=page.getByLabel('为出口压力字段选择上游字段');
  await expect(picker.locator('option')).toHaveCount(3);
  await expect(picker.locator('option').nth(2)).toContainText('reading → outlet');
  await picker.selectOption({index:2});
  await capture(page,'selection');
  await button(page,'应用到节点').click();
  await fresh();
  const refs=page.locator('[aria-label="字段继承"]');
  await expect(refs).toContainText('引用有效');
  await capture(page,'paired');
  await button(edges.nth(1),'删除连线').click();
  await expect(refs).toContainText('继承失效');
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 8');
  expect(state.graph.edges.map(e=>[e.from.nodeId,e.from.portId,e.to.portId])).toEqual([['in','reading','inlet'],['pair','paired','rows']]);
  expect(state.editor.fieldReferences).toMatchObject([{target:'pair',parameter:'valueField',nodeId:'out',portId:'reading',fieldId:'pressure',toPort:'outlet'}]);
  expect(JSON.parse(state.graph.nodes[2].configJson)).toEqual({valueField:'pressure'});
  await open(page);
  await pair.locator('.graph-node-handle').click();
  await expect(refs).toContainText('继承失效');
  await capture(page,'disconnected');
  await button(pair,'配置').click();
  await expect(page.getByLabel('出口压力字段',{exact:true})).toHaveValue('pressure');
  await button(page,'应用到节点').click();
  await expect(page.getByRole('dialog')).toContainText('继承失效');
  await button(page,'关闭配置').click();
  await other.dragTo(outlet);
  await expect(refs).toContainText('引用有效');
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 9');
  expect(state.graph.edges.at(-1)).toMatchObject({from:{nodeId:'out',portId:'reading'},to:{nodeId:'pair',portId:'outlet'}});
  await button(page,'算子管理').click();
  await page.locator('.operator-card').filter({hasText:'同泵配对'}).click();
  await expect(page.locator('.port-map')).toContainText('按组集合');
  await expect(page.locator('.port-map')).toContainText('DECIMAL(8,2) MPa');
  await capture(page,'catalog');
});

test('窄屏键盘误接滚动到目标，切换节点后取消连线',async({page})=>{
  await page.setViewportSize({width:390,height:844});
  await setup(page);
  await open(page);
  const rows=port(page,'group','输入 rows');
  await port(page,'in','输出 reading').press('Enter');
  await rows.press('Enter');
  await expect(rows).toBeFocused();
  await expect(rows).toBeInViewport({ratio:0.95});
  await expect(rows).toHaveAttribute('aria-invalid','true');
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(390);
  await capture(page,'mobile');
  const paired=port(page,'pair','输出 paired');
  await paired.press('Enter');
  await expect(rows).toHaveAttribute('data-match','compatible');
  await paired.press('Escape');
  await expect(rows).toHaveAttribute('data-match','');
  await expect(page.getByTestId('graph-edge')).toHaveCount(0);
});

test('正式画布从空结果节点连线、映射、保存再读，并处理授权撤回',async({page})=>{
  await page.setViewportSize({width:1600,height:960});
  const state=await setup(page);
  state.graph.nodes[3]=binding('publish',3);
  state.editor.positions.publish=state.editor.positions.group;
  delete state.editor.positions.group;
  state.targets=[{id:'receipt',objectId:'P001',spaceId:'plant',kind:'HTTP',bindingRevision:'9',
    fields:{dp:{type:'DECIMAL:8:2',unit:'MPa'}}}];
  await open(page);
  await port(page,'pair','输出 difference').click();
  await port(page,'publish','输入 result').click();
  await expect(page.getByTestId('graph-edge')).toHaveCount(1);
  const configure=button(node(page,'publish'),'配置');
  await configure.click();
  const panel=page.getByRole('dialog',{name:'配置结果输出'});
  const apply=button(panel,'应用到草稿');
  await panel.getByLabel('规则版本').fill('v1');
  await panel.getByLabel('授权目标').selectOption('receipt');
  await expect(apply).toBeDisabled();
  await panel.getByLabel('映射 dp').selectOption('delta');
  await panel.getByLabel('发布策略').selectOption('ON_CHANGE');
  await expect(apply).toBeDisabled();
  await panel.getByRole('checkbox',{name:'dp'}).check();
  await capture(page,'output-canvas');
  await apply.click();
  await expect(panel).toHaveCount(0);
  await button(page,'撤销').click();
  await configure.click();
  await expect(panel.getByLabel('授权目标')).toHaveValue('');
  await button(panel,'取消').click();
  await button(page,'重做').click();
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 8');
  expect(JSON.parse(state.graph.nodes[3].configJson)).toEqual({sourceNode:'pair',sourcePort:'difference',
    structure:'ROW',ruleVersion:'v1',target:'receipt',bindingRevision:'9',kind:'HTTP',
    fields:[{source:'delta',name:'dp',spec:{type:'DECIMAL:8:2',unit:'MPa'}}],publish:'ON_CHANGE',compare:['dp']});
  expect(state.editor.fieldReferences).toMatchObject([{target:'publish',parameter:'dp',nodeId:'pair',
    portId:'difference',fieldId:'delta',toPort:'result'}]);
  await open(page);
  await node(page,'publish').locator('.graph-node-handle').click();
  await button(page,'设置参数').click();
  await expect(panel.getByLabel('映射 dp')).toHaveValue('delta');
  await expect(panel.getByRole('checkbox',{name:'dp'})).toBeChecked();
  await panel.getByLabel('发布策略').selectOption('PERIODIC');
  await expect(apply).toBeEnabled();
  state.refused=true;
  await button(panel,'刷新目标').click();
  await expect(panel).toContainText('授权目标加载失败');
  await expect(apply).toBeDisabled();
  state.refused=false;
  await button(panel,'刷新目标').click();
  await expect(apply).toBeEnabled();
  state.targets=[];
  await button(panel,'刷新目标').click();
  await expect(panel).toContainText('当前空间暂无授权目标');
  await expect(apply).toBeDisabled();
  await button(panel,'取消').click();
  expect(state.revision).toBe('8');
});

test('多目标从旧修订显式启用，同源添加、撤回、统一撤销、保存重开及异版阻断',async({page})=>{
  await page.setViewportSize({width:1366,height:1080});
  const state=await setup(page);
  const spec={type:'DECIMAL:8:2',unit:'MPa'};
  const prior={sourceNode:'pair',sourcePort:'difference',structure:'ROW',ruleVersion:'v1',
    target:'ledger',bindingRevision:'9',kind:'HTTP',fields:[{name:'dp',source:'delta',spec}],publish:'EVERY_RESULT'};
  state.graph.nodes[3]=binding('publish',3,prior);
  state.editor.positions.publish=state.editor.positions.group;
  delete state.editor.positions.group;
  state.graph.edges=[{edgeId:'pipe',from:{nodeId:'pair',portId:'difference'},to:{nodeId:'publish',portId:'result'}}];
  state.targets=['ledger','screen'].map((id,i)=>({id,objectId:'P001',spaceId:'plant',kind:'HTTP',
    bindingRevision:i?'12':'9',fields:{dp:spec}}));
  state.profiles=state.targets.map(({id,bindingRevision})=>({
    target:id,bindingRevision,packageDigest:items[3].packageDigest,catalogGeneration:'7',
    roles:{delta:'VALUE'},usage:id==='ledger'?'GENERAL':'DISPLAY',periodicResult:false,
    confirmation:'ATTEMPT',allowLatest:id==='screen',allowBatch:true
  }));
  await open(page);
  const panel=page.getByRole('dialog',{name:'配置结果输出'});
  const apply=button(panel,'应用到草稿');
  const add=button(panel,'添加同源目标');
  const nav=panel.getByRole('navigation');
  await button(node(page,'publish'),'配置').click();
  await expect(panel).toContainText('旧修订尚未确认发布口径');
  await button(panel,'启用发布口径').click();
  await expect(panel.getByLabel('可靠性').locator('option[value=LATEST]')).toBeDisabled();
  await add.click();
  await expect(nav.getByRole('button')).toHaveCount(2);
  await expect(apply).toBeDisabled();
  await button(panel,'撤回新增').click();
  await expect(nav.getByRole('button')).toHaveCount(1);
  await add.click();
  await expect(panel.getByLabel('授权目标')).toHaveValue('');
  await panel.getByLabel('授权目标').selectOption('screen');
  await panel.getByLabel('映射 dp').selectOption('delta');
  await panel.getByLabel('可靠性').selectOption('LATEST');
  await panel.getByLabel('发送方式').selectOption('BATCH');
  await panel.getByLabel('发布策略').selectOption('PERIODIC');
  await panel.getByLabel('周期（毫秒）').fill('7000');
  await panel.getByLabel('周期（毫秒）').blur();
  await expect(apply).toBeEnabled();
  expect(state.graph.nodes[3]).toEqual(binding('publish',3,prior));
  await apply.click();
  await expect(page.getByTestId('graph-node')).toHaveCount(5);
  await button(page,'撤销').click();
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
  await button(page,'重做').click();
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 8');
  const [ledger,screen]=state.graph.nodes.slice(3);
  expect(screen.nodeId).not.toEqual(ledger.nodeId);
  const fields=[{...prior.fields[0],role:'VALUE'}];
  expect(JSON.parse(ledger.configJson)).toEqual({...prior,fields,
    publication:{stage:'UPDATE',mode:'SINGLE',retention:'ALL',confirmation:'ATTEMPT'}});
  expect(JSON.parse(screen.configJson)).toEqual({...prior,fields,target:'screen',bindingRevision:'12',
    publish:'PERIODIC',periodMillis:7000,repeat:true,
    publication:{stage:'UPDATE',mode:'BATCH',retention:'LATEST',confirmation:'ATTEMPT'}});
  expect(state.graph.edges[1]).toMatchObject({from:state.graph.edges[0].from,to:{nodeId:screen.nodeId,portId:'result'}});
  expect(state.editor.fieldReferences.map(r=>r.target)).toEqual(['publish',screen.nodeId]);

  await open(page,5);
  await button(node(page,screen.nodeId),'配置').click();
  await expect(panel.getByLabel('周期（毫秒）')).toHaveValue('7000');
  await expect(panel.getByLabel('可靠性')).toHaveValue('LATEST');
  await expect(panel.getByLabel('发送方式')).toHaveValue('BATCH');
  await expect(panel).toContainText('待正式预检');
  if(evidence)await panel.screenshot({path:evidence+'/binding-readback.png'});
  await panel.getByLabel('可靠性').selectOption('ALL');
  await expect(apply).toBeEnabled();
  state.targets[0].bindingRevision='10';
  await button(panel,'刷新目标').click();
  await expect(apply).toBeDisabled();
  await nav.getByRole('button',{name:/ledger/}).click();
  await expect(panel.getByRole('alert')).toContainText('版本或目标绑定已变');
  if(evidence)await panel.screenshot({path:evidence+'/binding-changed.png'});
  state.profiles[0].bindingRevision='10';
  await button(panel,'重新解析').click();
  await button(panel,'按当前目标重置映射和策略').click();
  await panel.getByLabel('映射 dp').selectOption('delta');
  await expect(apply).toBeEnabled();
  await expect(nav.getByRole('button',{name:/ledger/})).toContainText('绑定 R10');
  if(evidence)await panel.screenshot({path:evidence+'/binding-repaired.png'});
  state.refused=true;
  await button(panel,'刷新目标').click();
  await expect(panel).toContainText('无权查看当前空间目标');
  await expect(nav).toHaveCount(0);
  await expect(panel).not.toContainText('ledger');
  await expect(apply).toBeDisabled();
  await button(panel,'取消').click();
  expect(state.revision).toBe('8');
});

test('结果节点只能接一条流，虚拟测点保持逐次且取消不会写入草稿',async({page})=>{
  const state=await setup(page);
  state.graph.nodes[3]=binding('publish',3);
  state.editor.positions.publish=state.editor.positions.group;
  delete state.editor.positions.group;
  state.targets=[{id:'pressurePoint',objectId:'P001',spaceId:'plant',kind:'POINT',bindingRevision:'2',
    fields:{delta:{type:'DECIMAL:8:2',unit:'MPa'}}}];
  state.graph.edges=[{edgeId:'pipe',from:{nodeId:'pair',portId:'difference'},to:{nodeId:'publish',portId:'result'}}];
  await open(page);
  await port(page,'in','输出 reading').click();
  await port(page,'publish','输入 result').click();
  await expect(page.getByTestId('graph-edge')).toHaveCount(1);
  await expect(page.getByText(/每个结果节点只能连接一条结果流/)).toBeVisible();
  const panel=page.getByRole('dialog',{name:'配置结果输出'});
  for(const action of ['取消','应用到草稿']){
    await button(node(page,'publish'),'配置').click();
    await panel.getByLabel('规则版本').fill('v1');
    await expect(panel.getByLabel('授权目标')).toHaveValue('');
    await panel.getByLabel('授权目标').selectOption('pressurePoint');
    await expect(panel.getByLabel('发布策略')).toHaveCount(0);
    await expect(panel).toContainText('每次有效结果都更新');
    await button(panel,action).click();
    await expect(panel).toHaveCount(0);
  }
  await button(page,'保存草稿').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 8');
  expect(JSON.parse(state.graph.nodes[3].configJson)).toMatchObject({kind:'POINT',
    target:'pressurePoint',publish:'EVERY_RESULT',sourcePort:'difference'});
});
