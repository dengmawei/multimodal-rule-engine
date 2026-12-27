import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir,readFile,writeFile} from 'node:fs/promises';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};
import {projection} from '../run-fixture.mjs';
import {release,migrating,rollback} from '../fixtures/release.mjs';

const plan=JSON.parse(await readFile(new URL('../../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json',import.meta.url)));
const keys=['input','associate','mean','output'];
const titles=['数据输入','成员关联','集合均值','结果输出'];
const items=keys.map((key,i)=>{
  const n=plan.nodes[key];
  const packageDigest=Object.keys(guides).find(d=>guides[d].operatorType===n.operatorType&&guides[d].packageVersion===n.packageVersion);
  return {operationId:key,packageId:n.packageId,packageVersion:n.packageVersion,operatorType:n.operatorType,
    displayName:titles[i],state:'AVAILABLE',selection:'LISTED',catalogGeneration:'2',packageDigest};
});
const evidence=process.env.GRAPH_EVIDENCE;
const digest=items[0].packageDigest;
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const graphId='group-temperature';
let vite,origin,state;
const blank=()=>({nodes:[],edges:[],terminals:[]});
const typeOf=node=>items.find(i=>i.operatorType===node.operatorType).operationId;
function analysis(graph){
  const nodes=graph.nodes.map(node=>{
    const key=typeOf(node);
    const ports=[];
    for(const {from,to} of plan.edges){
      if(from.nodeId===key)ports.push({direction:'OUTPUT',portId:from.portId,
        fields:[{path:{input:'temperature',associate:'members',mean:'mean'}[key],type:key==='associate'?'ARRAY':'FLOAT64',unit:'℃'}]});
      if(to.nodeId===key)ports.push({direction:'INPUT',portId:to.portId});
    }
    return {...node,normalizedConfigJson:node.configJson,validationAttempt:'checked',ports};
  });
  if(state.missing){
    const diagnostics=nodes.map((node,i)=>({severity:'ERROR',nodeId:node.nodeId,
      code:i?'BLOCKED_BY_UPSTREAM':'BINDING_MISSING',edgeId:graph.edges[i-1]?.edgeId,
      portId:i?undefined:'reading',fieldPath:i?undefined:'properties.de'}));
    return {status:'INVALID',nodes,diagnostics:diagnostics.reverse()};
  }
  if(graph.edges.length!==3)return {status:'PARTIAL',nodes,diagnostics:[]};
  return {status:'VALID',diagnostics:[],nodes,plan:{stages:[],exchanges:[],
    graphFingerprint:digest,planningInputFingerprint:digest,planFingerprint:digest}};
}
async function fixture(req,res,next){
  const path=req.url.split('?')[0];
  function send(body,status=200){
    res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});
    res.end(JSON.stringify(body));
  }
  if(path==='/workbench-runtime.json')return send({pluginOrigin:'http://127.0.0.1:55999'});
  if(!path.startsWith('/api/'))return next();
  if(req.headers.authorization!=='Bearer '+'T'.repeat(40))return send({code:'UNAUTHENTICATED'},401);
  const chunks=[];
  for await(const chunk of req)chunks.push(chunk);
  const body=chunks.length?JSON.parse(Buffer.concat(chunks)):null;
  if(path.endsWith('/operator-access'))return send({actorId:state.actor,spaceId:'plant-a',upload:false,manage:false,graphWrite:true});
  if(path.endsWith('/catalog'))return send({items:items.map((item,i)=>state.restrict&&i===2?{...item,selection:'RESTRICTED'}:item),nextAfter:null});
  if(path.endsWith('/descriptor')){
    const {packageId,packageVersion,operatorType}=items.find(i=>i.packageDigest===path.split('/').at(-2));
    return send({packageId,packageVersion,operatorType,packageFormatVersion:'1.1-candidate',
      compatibility:{frontendBridgeMajor:1,javaRelease:17,backendSdkMajor:1,contractProfile:'wp01-candidate-1'},
      frontend:{mode:'iframe',entry:'frontend/index.html',previewContextProfile:'PACKAGE_PREVIEW_V1',requestedCapabilities:['config.validate']}});
  }
  if(path.endsWith('/graph-directory'))return send({items:[{graphId,title:state.title,revision:state.revision,analysisState:'PARTIAL'}],nextAfter:null});
  if(path.endsWith('/graphs')){
    state.creates++;
    state.title=body.title;
    return send({graphId,resultRevision:'0',requestId:body.requestId});
  }
  if(path.endsWith('/graphs/'+graphId))return state.denied?send({code:'FORBIDDEN'},403):
    send({graphId,title:state.title,revision:state.revision,graphJson:JSON.stringify(state.graph),
      editorStateJson:state.positions,analysis:analysis(state.graph)});
  if(path.endsWith('/plan-preview')){
    const graph=JSON.parse(body.graphJson);
    state.previews.push(graph);
    return send({graphId,revision:body.expectedRevision,saveId:body.saveId,inputFingerprint:digest,analysis:analysis(graph)});
  }
  if(state.versions&&path.endsWith('/runs'))return send({spaceId:'plant-a',sequence:String(++state.sequence),
    observedAt:new Date().toISOString(),fresh:true,items:[]});
  if(state.versions&&path.endsWith('/point-rules/'+graphId)&&!state.controlDenied)return send(state.versions);
  if(state.command&&path.includes('/commands'))return state.command(req.method,path,body,send);
  if(path.endsWith('/point-rules/'+graphId)){
    return state.controlDenied?send({code:'SCOPE_DENIED'},403):send({graphId,controlRevision:'0',ownerEpoch:'0',
      actions:[],instance:'IDLE',published:null,run:null,reason:null});
  }
  if(path.endsWith('/point-rules/'+graphId+'/commands')){
    state.writes++;
    return send({...body,phase:'REJECTED',reason:'CONTROL_REVISION_CONFLICT'});
  }
  if(path.includes('/sample-starts/admission/')){
    const phase=path.split('/').at(-1);
    const changed=state.verdict==='MEMBERS_CHANGED';
    return send({...body,phase,decision:{code:state.verdict??'PUBLISHABLE',nodeIds:changed?keys:state.verdict==='CAPABILITY_MISSING'?['associate']:[],
      added:changed?['P103']:[],removed:[],bindingChanges:changed?['P103']:[],missing:changed?['P103']:[],trafficWarning:state.verdict==='STARTABLE'}});
  }
  if(path.endsWith('/saves')){
    state.writes++;
    if(state.revision!==body.expectedRevision)return send({code:'GRAPH_REVISION_CONFLICT'},409);
    state.graph=JSON.parse(body.graphJson);
    state.positions=body.editorStateJson;
    state.title=body.title;
    state.revision=String(Number(state.revision)+1);
    state.receipt={graphId,operationId:'save',saveId:body.saveId,expectedRevision:body.expectedRevision,
      resultRevision:state.revision,phase:'COMMITTED',analysisState:analysis(state.graph).status,reason:null,waitingCode:null};
    if(state.timeout)return send({code:'RESULT_UNKNOWN'},504);
    return send(state.receipt);
  }
  if(path.endsWith('/graph-save-requests/'+state.receipt?.saveId)){
    state.queries.push(req.method);
    return send(state.receipt);
  }
  return send({code:'NOT_FOUND'},404);
}
test.beforeAll(async()=>{
  if(evidence)await mkdir(evidence,{recursive:true});
  vite=await createServer({server:{host:'127.0.0.1',port:Number(process.env.GRAPH_FIXTURE_PORT||0),strictPort:true,hmr:false},
    plugins:[{name:'graph-http-fixture',configureServer(server){server.middlewares.use(fixture);}}]});
  await vite.listen();
  origin='http://localhost:'+Number(process.env.GRAPH_MANAGEMENT_PORT||vite.httpServer.address().port);
});
test.beforeEach(()=>{
  state={actor:'editor',graph:blank(),title:'机组实时均温',revision:'0',positions:'{}',previews:[],writes:0,queries:[],creates:0};
});
test.afterAll(async()=>{await vite?.close();});
async function login(page){
  await page.getByLabel('空间 ID').fill('plant-a');
  await page.getByLabel('测试访问凭据').fill('T'.repeat(40));
  await button(page,'连接工作台').click();
  await button(page,'规则编排').click();
}
async function create(page){
  await page.goto(origin);
  await login(page);
  await page.getByLabel('新规则名称').fill('机组实时均温');
  await button(page,'创建规则').click();
  await page.locator('.temperature-sample summary').click();
}
async function capture(page,name){
  if(evidence)await page.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}
const selected=page=>page.locator('.graph-node-selected .graph-node-handle');
test('空白画布三种连线、误连拒绝、键盘撤销和缺绑恢复',async({browser})=>{
  const viewport={width:1440,height:900};
  const context=await browser.newContext({viewport,...(evidence?{recordVideo:{dir:evidence,size:viewport}}:{})});
  const page=await context.newPage();
  try{
    await create(page);
    await button(page,'添加四个节点').click();
    const port=name=>button(page,name);
    await expect(port('输出 reading')).toHaveCount(1);
    await port('输出 reading').click();
    await port('输入 collection').click();
    await expect(page.getByRole('alert').filter({hasText:'缺少成员集合'})).toBeVisible();
    await expect(page.getByTestId('graph-edge')).toHaveCount(0);
    await capture(page,'incompatible');
    await port('输出 reading').dragTo(port('输入 sample'));
    await expect(page.getByTestId('graph-edge')).toHaveCount(1);
    await port('输出 members').click();
    await port('输入 collection').click();
    await port('输出 average').click();
    await button(page,'推荐连接 · 结果输出 / result').click();
    await expect(page.getByTestId('graph-edge')).toHaveCount(3);
    await expect(selected(page)).toBeFocused();
    await page.keyboard.press('ArrowLeft');
    await expect(selected(page)).toHaveText('集合均值');
    await page.keyboard.press('Control+z');
    await expect(page.getByTestId('graph-edge')).toHaveCount(2);
    await page.keyboard.press('Control+Shift+z');
    await expect(page.getByTestId('graph-analysis-status')).toHaveText('校验通过');
    const graph=state.previews.at(-1);
    const types=Object.fromEntries(graph.nodes.map(node=>[node.nodeId,typeOf(node)]));
    const endpoint=end=>types[end.nodeId]+'.'+end.portId;
    const ports=edge=>[endpoint(edge.from),endpoint(edge.to)];
    expect(graph.edges.map(ports)).toEqual(plan.edges.map(e=>[e.from.nodeId+'.'+e.from.portId,e.to.nodeId+'.'+e.to.portId]));
    for(const [i,node] of graph.nodes.entries()){
      const expected=plan.nodes[keys[i]].config;
      expect(JSON.parse(node.configJson)).toEqual(i<2?{...expected,snapshot:plan.snapshot}:expected);
    }
    expect(graph.nodes.map(n=>n.packageDigest)).toEqual(items.map(i=>i.packageDigest));
    await expect(page.locator('.graph-detail .field-list').first()).toContainText('members');
    state.missing=true;
    await button(page,'预览计划').click();
    await page.getByRole('button',{name:/定位首个问题 · 数据输入/}).click();
    await expect(selected(page)).toBeFocused();
    await expect(selected(page)).toHaveText('数据输入');
    await capture(page,'missing');
    await button(page,'集合均值').click();
    await expect(page.locator('.graph-detail .field-list').filter({hasText:'members'})).toHaveCount(0);
    state.missing=false;
    await button(page,'预览计划').click();
    await expect(page.getByTestId('graph-analysis-status')).toHaveText('校验通过');
    expect(state.previews.at(-1)).toEqual(graph);
    await expect(page.locator('.graph-detail .field-list').first()).toContainText('members');
    await button(page,'保存草稿').click();
    await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
    expect(state.graph).toEqual(graph);
    if(evidence)await writeFile(evidence+'/graph.json',JSON.stringify(graph,null,2));
  }finally{
    await context.close();
    if(evidence){await page.video().saveAs(evidence+'/canvas.webm');await page.video().delete();}
  }
});
test('确认前限制原包时整组拒绝',async({page})=>{
  await create(page);
  state.restrict=true;
  await button(page,'添加四个节点').click();
  await expect(page.getByText(/禁止新引用.*未修改草稿/)).toBeVisible();
  await expect(page.getByTestId('graph-node')).toHaveCount(0);
});
test('不完整草稿、本地恢复、超时后再刷新只查询原保存',async({page})=>{
  await create(page);
  await button(page,'添加四个节点').click();
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
  await page.reload();await login(page);
  await button(page,'恢复本地草稿').click();
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 0');
  state.timeout=true;
  await button(page,'保存草稿').click();
  await expect(page.getByText('保存结果待确认',{exact:true})).toBeVisible();
  await page.getByLabel('规则名称',{exact:true}).fill('本地继续编辑');
  await page.reload();await login(page);
  await button(page,'恢复本地草稿').click();
  await expect(button(page,'重试原保存')).toHaveCount(0);
  await button(page,'查询原保存').click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  await expect(page.getByLabel('规则名称',{exact:true})).toHaveValue('本地继续编辑');
  expect([state.creates,state.writes,state.queries]).toEqual([1,1,['GET']]);
  await button(page,'退出工作台').click();
  expect(await page.evaluate(()=>Object.keys(sessionStorage))).toEqual([]);
});
test('断网时保留编辑和保存身份，重连后只读查证',async({page,context})=>{
  await create(page);
  await page.getByLabel('规则名称',{exact:true}).fill('断网保留');
  await context.setOffline(true);
  await button(page,'保存草稿').click();
  await expect(page.getByText('保存结果待确认',{exact:true})).toBeVisible();
  const id=await page.locator('.graph-notice code').innerText();
  await context.setOffline(false);
  const query=page.waitForRequest(r=>r.url().endsWith('/graph-save-requests/'+id));
  await button(page,'查询原保存').click();
  expect((await query).method()).toBe('GET');
  await expect(button(page,'保存草稿')).toBeDisabled();
  await expect(page.getByLabel('规则名称',{exact:true})).toHaveValue('断网保留');
  expect(state.writes).toBe(0);
});
test('冲突显示差异且不可覆盖，切换主体与拒读不恢复本地内容',async({page})=>{
  await create(page);
  await page.getByLabel('规则名称',{exact:true}).fill('未提交名称');
  state.title='其他用户提交';state.revision='1';
  await button(page,'保存草稿').click();
  await page.getByRole('button',{name:/对比修订/}).click();
  await expect(button(page,'保存草稿')).toBeDisabled();
  await expect(page.getByRole('table',{name:'修订差异'})).toContainText('其他用户提交');
  await capture(page,'conflict');
  state.actor='another';await page.reload();await login(page);
  await expect(button(page,'恢复本地草稿')).toHaveCount(0);
  state.actor='editor';state.denied=true;await page.reload();await login(page);
  await button(page,'恢复本地草稿').click();
  await expect(page.getByText(/当前账户无权查看此规则/)).toBeVisible();
  await expect(page.getByText('未提交名称')).toHaveCount(0);
  expect(state.writes).toBe(1);
});
for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]){
  test('四节点查询、定位与返回 '+width+'×'+height,async({page})=>{
    state.graph={nodes:keys.map((key,i)=>({nodeId:key,packageDigest:items[i].packageDigest,operatorType:items[i].operatorType,
      catalogGeneration:'2',configJson:JSON.stringify(i<2?{...plan.nodes[key].config,snapshot:plan.snapshot}:plan.nodes[key].config)})),edges:plan.edges};
    state.positions=JSON.stringify({positions:Object.fromEntries(keys.map((key,i)=>[key,{x:36+i%2*260,y:42+Math.floor(i/2)*186}]))});
    await page.setViewportSize({width,height});
    await page.goto(origin);await login(page);
    await page.getByLabel('查找规则').fill('机组');
    await page.locator('.rule-row').click();
    await button(page,'集合均值').click();
    await button(page,'算子管理').click();
    await button(page,'返回').click();
    await expect(selected(page)).toBeFocused();
    await expect(selected(page)).toHaveText('集合均值');
    await expect(button(page,'输出 average')).toBeInViewport({ratio:0.95});
    expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBe(width);
    await capture(page,'canvas-'+width);
  });
}

test('均温计划按保存修订重查成员、能力和资源',async({page})=>{
  state.graph={nodes:keys.map((key,i)=>({nodeId:key,packageDigest:items[i].packageDigest,operatorType:items[i].operatorType,
    catalogGeneration:'2',configJson:JSON.stringify(i<2?{...plan.nodes[key].config,snapshot:plan.snapshot}:plan.nodes[key].config)})),edges:plan.edges};
  await page.goto(origin);await login(page);
  await page.locator('.rule-row').click();
  const preview=page.getByTestId('point-preview');
  for(const label of ['G1','P101','P102','分母 2','逐泵等权','15 秒','每次新采样','目标 A','1.0.0']){
    await expect(preview).toContainText(label);
  }
  await preview.locator('summary').click();
  await expect(preview).toContainText('pump-temperature');
  if(evidence)await preview.screenshot({path:evidence+'/preview.png',animations:'disabled'});
  await preview.locator('summary').click();
  state.verdict='MEMBERS_CHANGED';
  await button(page,'发布检查').click();
  await expect(preview).toContainText('新增 P103');
  await expect(preview).toContainText('重新确认');
  await button(page,'算子管理').click();
  await button(page,'返回').click();
  await expect(preview).toContainText('缺绑 P103');
  if(evidence)await preview.screenshot({path:evidence+'/members.png',animations:'disabled'});
  await preview.getByRole('button',{name:'定位成员关联'}).click();
  await expect(selected(page)).toHaveText('成员关联');
  for(const [code,message] of [['SCOPE_DENIED','失权'],['CAPABILITY_MISSING','能力不足'],
      ['WAITING_CAPACITY','等待资源'],['STARTABLE','吞吐未知']]){
    state.verdict=code;
    await button(page,'启动检查').click();
    await expect(preview).toContainText(message);
    await expect(preview).not.toContainText('新增 P103');
    if(evidence)await preview.screenshot({path:evidence+'/'+code+'.png',animations:'disabled'});
  }
  await expect(button(page,'运行此修订')).toBeVisible();
  await button(page,'算子管理').click();
  await button(page,'返回').click();
  await expect(preview).toBeVisible();
  await expect(button(page,'运行此修订')).toHaveCount(0);
  await page.getByLabel('有效期（秒）').fill('90');
  await page.getByLabel('有效期（秒）').blur();
  await expect(preview).toHaveCount(0);
  await expect.poll(()=>state.previews.at(-1)?.nodes[1].configJson).toContain('90000');
  expect(state.writes).toBe(0);
});

async function openVersions(page,row){
  state.graph={nodes:keys.map((key,i)=>({nodeId:key,packageDigest:items[i].packageDigest,operatorType:items[i].operatorType,
    catalogGeneration:'2',configJson:JSON.stringify(i<2?{...plan.nodes[key].config,snapshot:plan.snapshot}:plan.nodes[key].config)})),edges:plan.edges};
  state.versions=row;
  state.sequence=0;
  await page.goto(origin);
  await login(page);
  await page.locator('.rule-row').click();
  const panel=page.getByTestId('point-versions');
  await panel.locator('summary').first().click();
  await expect(panel).toContainText('版本差异与准入');
  return panel;
}

async function recordRelease(panel,name,log){
  if(!evidence)return;
  await panel.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
  await writeFile(evidence+'/'+name+'.json',JSON.stringify(log,null,2));
}

function recordCommand(calls,respond){
  state.command=(method,path,body,send)=>{
    const call={method,path,body};
    calls.push(call);
    return respond(method,path,body,(result,status=200)=>{
      Object.assign(call,{status,result});
      return send(result,status);
    });
  };
}

test('候选偏好与报告绑定，发布未知查原命令，启动只用已发布计划',async({page})=>{
  const row={graphId,controlRevision:'0',ownerEpoch:'0',actions:[],instance:'IDLE',published:null,run:null,
    releaseReview:release(digest,'plant-a',graphId,'0')};
  const calls=[];
  let publish;
  recordCommand(calls,(method,path,body,send)=>{
    if(method==='POST'&&body.action==='PUBLISH'){
      publish=body;
      return send({code:'RESULT_UNKNOWN'},504);
    }
    if(method==='GET'){
      row.controlRevision='1';
      row.published={id:'pub',version:'V4',groupId:'G1',graphRevision:'0',snapshotRevision:'1',
        planFingerprint:publish.planFingerprint,members:['P101','P102'],targets:['A R4'],changes:[],
        preference:'HIGH_THROUGHPUT',calendar:row.releaseReview.choices[2].calendar};
      return send({...publish,phase:'CONFIRMED',instance:'IDLE',revision:'1'});
    }
    Object.assign(row,{controlRevision:'2',ownerEpoch:'1',instance:'RUNNING',operationId:'running',
      run:{...row.published,id:'running'}});
    return send({...body,phase:'CONFIRMED',instance:'RUNNING',effectiveOperation:'running',revision:'2'});
  });
  const panel=await openVersions(page,row);
  const select=panel.getByLabel('运行偏好');
  await expect(select).toHaveValue('BALANCED');
  await expect(panel).toContainText('允许复用原报告');
  await expect(panel).toContainText('line V3');
  await select.selectOption('LOW_LATENCY');
  await expect(panel).toContainText('尚缺匹配的试算报告');
  await expect(button(page,'发布此修订')).toHaveCount(0);
  await select.selectOption('RESOURCE_SAVING');
  await expect(panel).toContainText('无写权');
  await expect(button(page,'发布此修订')).toHaveCount(0);
  await select.selectOption('HIGH_THROUGHPUT');
  await expect(panel).toContainText('保留原报告');
  await recordRelease(panel,'review',row.releaseReview);
  for(const name of ['发布此修订','核对并发布','确认提交'])await button(page,name).click();
  await expect(page.getByRole('dialog')).toContainText('结果待核实');
  await expect(select).toBeDisabled();
  await button(page,'关闭').click();
  await expect(button(page,'发布此修订')).toHaveCount(0);
  await panel.getByRole('button',{name:/查看请求/}).click();
  await button(page,'查证原请求').click();
  await expect(page.getByRole('dialog')).toContainText('发布已确认，未自动启动');
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  await expect(panel).toContainText('已发布 · V4');
  await expect(panel).toContainText('运行实例 · 暂无');
  expect(calls.map(c=>c.method)).toEqual(['POST','GET']);
  expect(calls[1].path).toBe(calls[0].path+'/'+publish.requestId);
  expect(publish.planFingerprint).toBe(row.releaseReview.choices[2].review.data.candidate.planFingerprint);
  await select.selectOption('BALANCED');
  state.verdict='STARTABLE';
  for(const name of ['启动已发布版','核对并启动','确认提交'])await button(page,name).click();
  await expect(page.getByRole('dialog')).toContainText('操作已确认');
  await button(page,'关闭').click();
  await expect(panel).toContainText('运行实例 · V4');
  expect(calls[2].body).toMatchObject({action:'START',planFingerprint:publish.planFingerprint,controlRevision:'1'});
  expect(calls[2].body.requestId).not.toBe(publish.requestId);
  await recordRelease(panel,'publish-start',{calls,row});
});

test('候选属于旧修订时隐藏旧报告，重查失权后清空候选',async({page})=>{
  const row={graphId,controlRevision:'0',ownerEpoch:'0',actions:[],instance:'IDLE',published:null,run:null,
    releaseReview:release(digest,'plant-a',graphId,'8')};
  const panel=await openVersions(page,row);
  await expect(panel).toContainText('复核依据与保存稿不一致');
  await expect(panel).not.toContainText('previous-report');
  await expect(button(page,'发布此修订')).toHaveCount(0);
  row.releaseReview=release(digest,'plant-a',graphId,'0');
  row.releaseReview.actions=[];
  await button(page,'重查版本').click();
  await expect(panel).toContainText('当前无发布权限');
  await expect(button(page,'发布此修订')).toHaveCount(0);
  state.controlDenied=true;
  await button(page,'重查版本').click();
  await expect(panel).toContainText('没有运行控制权限');
  await expect(panel.getByLabel('运行偏好')).toHaveCount(0);
  expect(state.writes).toBe(0);
});

test('完整接续先定位旧责任，日历和告警阻止回退，确认后按各分区独立进度回读',async({page})=>{
  const releaseVersion={graphRevision:'0',planFingerprint:digest,groupId:'G1',snapshotRevision:'1',
    targets:['A R7'],members:['P101','P102'],changes:[],version:'V4'};
  const version=confirmed=>({...migrating(confirmed),graphId,operationId:'running',
    published:{...releaseVersion,id:'pub'},run:{...releaseVersion,id:'running'}});
  const panel=await openVersions(page,version(false));
  await expect(panel).toContainText('旧版未决交付 1 笔');
  await expect(panel.getByText(/worker-1/)).toHaveCount(0);
  await panel.getByRole('button',{name:/定位 V3/}).click();
  await expect(panel.locator('[data-effect="effect-52"]')).toBeFocused();
  await expect(panel.locator('[data-effect="effect-52"]')).toContainText('原尝试 original-52');
  await expect(button(page,'回退版本')).toHaveCount(0);
  await recordRelease(panel,'pending',state.versions);
  const row=state.versions=version(true);
  const decision=row.ROLLBACK.continuity;
  const boundary=decision.calendar.commonBoundary;
  decision.calendar.commonBoundary=null;
  await button(page,'重查交接记录').click();
  await expect(panel).toContainText('日历没有共同边界');
  await expect(button(page,'回退版本')).toHaveCount(0);
  decision.calendar.commonBoundary=boundary;
  decision.pending=[{kind:'ALARM',nodeId:'trip',version:'V4',reference:'A1'}];
  await button(page,'重查版本').click();
  await expect(panel).toContainText('未恢复告警 A1');
  await expect(panel).toContainText('不生成恢复事件');
  await expect(button(page,'回退版本')).toHaveCount(0);
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  await recordRelease(panel.locator('.decision'),'alarm',row);
  decision.pending=[];
  await button(page,'重查版本').click();
  await expect(panel).toContainText('worker-1 → worker-2');
  expect(state.writes).toBe(0);
  const calls=[];
  recordCommand(calls,(method,path,body,send)=>{
    const intent=calls[0].body;
    if(method==='POST')return send({code:'RESULT_UNKNOWN'},504);
    const partitions=row.transfer.partitions;
    const partial=calls.length===2;
    return send({...intent,phase:'CONFIRMED',effectiveVersion:'V3',effectiveOperation:'running',
      instance:'RUNNING',revision:'5',partitions:partial?partitions.slice(0,1):partitions});
  });
  for(const name of ['回退版本','核对并回退版本','确认提交'])await button(page,name).click();
  await expect(page.getByRole('dialog')).toContainText('结果待核实');
  await button(page,'查证原请求').click();
  await expect.poll(()=>calls.length).toBe(2);
  await expect(page.getByRole('dialog')).toContainText('结果待核实');
  await button(page,'查证原请求').click();
  await expect(page.getByRole('dialog')).toContainText('已确认交接到 V3');
  await button(page,'关闭').click();
  await expect(panel).toContainText('等待各分区进度更新');
  await button(page,'结束核对').click();
  await expect(button(page,'回退版本')).toHaveCount(0);
  state.versions=rollback(row);
  state.versions.run.version='V3';
  await button(page,'重查版本').click();
  await expect(panel).toContainText('已交接 V4 → V3');
  await button(page,'展开运维详情').click();
  await expect(panel.locator('.line .next')).toHaveText(['54','38']);
  expect(calls.map(c=>c.method)).toEqual(['POST','GET','GET']);
  for(const call of calls.slice(1))expect(call.path).toBe(calls[0].path+'/'+calls[0].body.requestId);
  await recordRelease(panel.locator('.progress'),'rollback',{calls,row:state.versions});
});

test('正式发布独立确认，拒绝后重查权限，不能把启动检查当作生效',async({page})=>{
  state.graph={nodes:keys.map((key,i)=>({nodeId:key,packageDigest:items[i].packageDigest,operatorType:items[i].operatorType,
    catalogGeneration:'2',configJson:JSON.stringify(i<2?{...plan.nodes[key].config,snapshot:plan.snapshot}:plan.nodes[key].config)})),edges:plan.edges};
  await page.goto(origin);await login(page);
  await page.locator('.rule-row').click();
  state.verdict='STARTABLE';
  await button(page,'启动检查').click();
  await button(page,'运行此修订').click();
  const panel=page.getByTestId('point-versions');
  await expect(panel).toContainText('已发布 · 暂无');
  await expect(button(page,'启动已发布版')).toHaveCount(0);
  state.verdict='PUBLISHABLE';
  await button(page,'发布此修订').click();
  await button(page,'核对并发布').click();
  expect(state.writes).toBe(0);
  await button(page,'确认提交').click();
  await expect(page.getByRole('dialog')).toContainText('CONTROL_REVISION_CONFLICT');
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  state.controlDenied=true;
  await button(page,'重查版本').click();
  await expect(panel).toContainText('没有运行控制权限');
  await expect(button(page,'发布此修订')).toHaveCount(0);
  expect(state.writes).toBe(1);
});

test('发布回执丢失后切换草稿，重开原图仅能查原命令',async({page})=>{
  state.graph={nodes:keys.map((key,i)=>({nodeId:key,packageDigest:items[i].packageDigest,operatorType:items[i].operatorType,
    catalogGeneration:'2',configJson:JSON.stringify(i<2?{...plan.nodes[key].config,snapshot:plan.snapshot}:plan.nodes[key].config)})),edges:plan.edges};
  let request;
  const methods=[];
  await page.route('**/graphs/another',route=>route.fulfill({json:{graphId:'another',title:'另一份草稿',revision:'0',
    graphJson:JSON.stringify(blank()),editorStateJson:'{}',analysis:analysis(blank())}}));
  await page.route('**/point-rules/*/commands**',async route=>{
    const req=route.request();
    methods.push(req.method());
    if(req.method()==='POST'){
      request=req.postDataJSON();
      return route.abort();
    }
    expect(req.url()).toContain('/commands/'+request.requestId);
    await route.fulfill({json:{...request,phase:'CONFIRMED',revision:'1',instance:'IDLE'}});
  });
  await page.goto(origin);await login(page);
  await page.locator('.rule-row').click();
  const panel=page.getByTestId('point-versions');
  await panel.locator('summary').click();
  for(const name of ['发布此修订','核对并发布','确认提交'])await button(page,name).click();
  await expect(page.getByRole('dialog')).toContainText('结果待核实');
  await button(page,'关闭').click();
  for(const id of ['another',graphId]){
    await button(page,'切换 / 新建').click();
    await page.getByLabel('规则 ID',{exact:true}).fill(id);
    await button(page,'打开规则').click();
    await expect(page.getByLabel('规则名称',{exact:true})).toHaveValue(id==='another'?'另一份草稿':state.title);
  }
  await panel.locator('summary').click();
  await expect(button(page,'发布此修订')).toHaveCount(0);
  await panel.getByRole('button',{name:/查看请求/}).click();
  await button(page,'查证原请求').click();
  await expect(page.getByRole('dialog')).toContainText('发布已确认');
  expect(methods).toEqual(['POST','GET']);
});

test('交接拒绝不兼容节点，响应丢失后只查原命令，迟到确认不复活实例',async({page})=>{
  state.graph={nodes:keys.map((key,i)=>({nodeId:key,packageDigest:items[i].packageDigest,operatorType:items[i].operatorType,
    catalogGeneration:'2',configJson:JSON.stringify(i<2?{...plan.nodes[key].config,snapshot:plan.snapshot}:plan.nodes[key].config)})),edges:plan.edges};
  const release={groupId:'G1',graphRevision:'1',snapshotRevision:'1',members:['P101','P102'],
    targets:['A R7'],changes:[],planFingerprint:digest};
  const row={graphId,controlRevision:'3',ownerEpoch:'1',instance:'RUNNING',actions:['ACTIVATE'],operationId:'run',
    run:{...release,id:'run',version:'V3'},published:{...release,id:'pub',version:'V4',targets:['A R7','B R1']},
    ACTIVATE:{from:'V3',to:'V4',affected:['associate'],differences:['绑定变化']},
    transfer:{segments:[],commitSeq:'3',nextPosition:'3'}};
  let submitted;
  const methods=[];
  let seq=0;
  await page.route('**/plant-a/runs',route=>{
    const snapshot=projection(++seq);
    const item={...snapshot.items[0],...row,runScope:'run',latestVersion:'V4'};
    return route.fulfill({json:{...snapshot,spaceId:'plant-a',items:[item]}});
  });
  await page.route('**/point-rules/'+graphId,route=>route.fulfill({json:row}));
  await page.route('**/runs/run/commands**',route=>{
    const request=route.request();
    methods.push(request.method());
    if(request.method()==='POST'){
      submitted=request.postDataJSON();
      return route.abort();
    }
    expect(request.url()).toContain('/commands/'+submitted.requestId);
    row.instance='STOPPED';
    row.controlRevision='5';
    row.ownerEpoch='2';
    row.actions=[];
    row.run={...row.published,id:'current'};
    delete row.ACTIVATE;
    return route.fulfill({json:{...submitted,phase:'CONFIRMED',instance:'RUNNING',revision:'4',
      effectiveVersion:'V4',effectiveOperation:'run',nextPosition:'3'}});
  });
  await page.goto(origin);await login(page);
  await page.locator('.rule-row').click();
  const panel=page.getByTestId('point-versions');
  await panel.locator('summary').click();
  await expect(panel).toContainText('受影响节点 associate');
  await expect(button(page,'切换版本')).toHaveCount(0);
  row.ACTIVATE.affected=[];
  await button(page,'重查版本').click();
  for(const name of ['切换版本','核对并切换版本','确认提交'])await button(page,name).click();
  await expect(page.getByRole('dialog')).toContainText('结果待核实');
  await button(page,'关闭').click();
  await button(page,'运行监控').click();
  await page.locator('button.obs-row:visible').first().click();
  const controls=page.locator('.obs-commands');
  await expect(controls.getByRole('button',{name:'切换版本'})).toHaveCount(0);
  await controls.getByRole('button',{name:/查看请求/}).click();
  await expect(page.getByRole('dialog')).toContainText(submitted.requestId);
  await button(page,'关闭').click();
  await button(page,'规则编排').click();
  await panel.getByRole('button',{name:/查看请求/}).click();
  await button(page,'查证原请求').click();
  await expect(page.getByRole('dialog')).toContainText('已确认交接到 V4');
  await button(page,'关闭').click();
  await button(page,'结束核对').click();
  await expect(panel).toContainText('已停止');
  await expect(button(page,'切换版本')).toHaveCount(0);
  expect(methods).toEqual(['POST','GET']);
});
