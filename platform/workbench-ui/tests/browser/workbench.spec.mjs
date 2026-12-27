import {test,expect} from '@playwright/test';
import {createServer} from 'node:http';
import {createServer as createViteServer} from 'vite';
import {mkdir} from 'node:fs/promises';
import {editBeforeSaveResponse} from '../acceptance/graph-save-response.mjs';

// Product Vue + actual browser + protocol fixture only. Real Java/MySQL/MinIO B2 remains separate.
const digest=`sha256:${'b'.repeat(64)}`;
const item={operationId:'installed',packageDigest:digest,state:'AVAILABLE',catalogGeneration:'1',packageId:'temperature',packageVersion:'1',operatorType:'industrial.temperature',displayName:'温度转换'};
const laterItem={...item,operationId:'installed-later',packageDigest:`sha256:${'c'.repeat(64)}`,displayName:'后续页算子'};
let pagedCatalog=false;
let vite,plugin,origin,pluginOrigin,third,thirdOrigin;let thirdRequests=0,count=0;const sessions=new Map(),requests=new Map();
const seenCredentials=[];
let failNextSessionQuery=false;
let graphCurrent,graphSave,graphSaveInput,saveCalls=0,returnGraphSaveReceipt=false;
const descriptor={packageFormatVersion:'1.1-candidate',packageId:'temperature',packageVersion:'1',operatorType:'industrial.temperature',
  compatibility:{frontendBridgeMajor:1},frontend:{mode:'iframe',entry:'frontend/index.html',previewContextProfile:'PACKAGE_PREVIEW_V1',requestedCapabilities:['config.validate']}};
function customPage() {
  return `<!doctype html><meta charset="utf-8"><label>精确系数<input id="factor"></label><button id="apply">应用修改</button><button id="validate">校验配置</button><a id="help" href="${thirdOrigin}/help">外部帮助</a><p id="validation"></p><p id="read-only"></p>
  <script>
    let binding,rev='0',ctx='0',config={};
    const send=(type,payload,id)=>parent.postMessage({...binding,type,payload,requestId:id||crypto.randomUUID(),editRevision:rev,contextRevision:ctx},${JSON.stringify(origin)});
    addEventListener('message',e=>{if(e.origin!==${JSON.stringify(origin)}||e.source!==parent)return;const m=e.data;
      if(m.type==='INIT') { const {bridgeVersion,sessionId,pageInstanceId,nodeId,packageDigest}=m;
        binding={bridgeVersion,sessionId,pageInstanceId,nodeId,packageDigest};config=m.payload.config;rev=m.editRevision;ctx=m.contextRevision;
        document.querySelector('#factor').value=config.factor||'';document.querySelector('#apply').disabled=m.payload.context.readOnly;
        send('INIT_ACK',{},m.requestId);
      }else if(m.type==='GET_CONFIG')send('CONFIG_RESULT',{config},m.requestId);
      else if(m.type==='CONTEXT_CHANGED'){ctx=m.contextRevision;document.querySelector('#apply').disabled=m.payload.readOnly;}
      else if(m.type==='RESPONSE')document.querySelector('#validation').textContent=m.payload.ok?m.payload.result.status:'NOT_COMPLETED';
    });
    document.querySelector('#apply').onclick=()=>{config={factor:document.querySelector('#factor').value,large:'9223372036854775807',nullable:null};rev=(BigInt(rev)+1n).toString();send('CONFIG_CHANGED',{config});};
    document.querySelector('#validate').onclick=()=>send('REQUEST',{capability:'config.validate',config});
    parent.postMessage({type:'READY',payload:{bridgeVersions:['1'],requiredCapabilities:['config.validate'],optionalCapabilities:[]}},${JSON.stringify(origin)});
  </script>`;
}
test.beforeAll(async()=>{
  third=createServer((req,res)=>{thirdRequests++;res.end('unexpected external navigation');});
  await new Promise(resolve=>third.listen(0,'127.0.0.1',resolve));thirdOrigin=`http://127.0.0.1:${third.address().port}`;
  plugin=createServer((req,res)=>{
    seenCredentials.push(req.headers.authorization??'');res.setHeader('Content-Type','text/html;charset=UTF-8');res.setHeader('Cache-Control','no-store');
    res.setHeader('Content-Security-Policy',`default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors ${origin}; connect-src 'none'; base-uri 'none'; form-action 'none'`);
    res.end(customPage());
  }); await new Promise(resolve=>plugin.listen(0,'127.0.0.1',resolve));pluginOrigin=`http://127.0.0.1:${plugin.address().port}`;
  vite=await createViteServer({server:{host:'127.0.0.1',port:0},plugins:[{name:'browser-protocol-fixture',configureServer(server){
    server.middlewares.use(async(req,res,next)=>{
      if(req.url==='/workbench-runtime.json'){res.setHeader('Content-Type','application/json');return res.end(JSON.stringify({pluginOrigin}));}
      if(!req.url?.startsWith('/api/'))return next();
      res.setHeader('Content-Type','application/json');
      if(req.headers.authorization!==`Bearer ${'U'.repeat(40)}`){res.statusCode=401;return res.end('{"code":"UNAUTHENTICATED"}');}
      const path=new URL(req.url,origin).pathname;
      if(path==='/api/t05/spaces/space/operator-access')
        return res.end(JSON.stringify({spaceId:'space',actorId:'manager',upload:true,manage:true,graphWrite:false}));
      if(path==='/api/workbench/spaces/space/graph-directory')return res.end('{"items":[],"nextAfter":null}');
      if(path==='/api/t05/spaces/space/catalog'){
        const after=new URL(req.url,origin).searchParams.get('after');
        if(pagedCatalog&&after===item.operationId)return res.end(JSON.stringify({items:[laterItem],nextAfter:null}));
        return res.end(JSON.stringify({items:[item],nextAfter:pagedCatalog?item.operationId:null}));
      }
      const laterPath=`/api/t05/spaces/space/installations/${laterItem.operationId}`;
      if(pagedCatalog&&path===laterPath)return res.end(JSON.stringify({spaceId:'space',operationId:laterItem.operationId,
        uploadId:'later-upload',status:'INSTALLED',packageDigest:laterItem.packageDigest,packageState:laterItem.state,
        catalogGeneration:laterItem.catalogGeneration,diagnostics:[]}));
      if(pagedCatalog&&path===laterPath+'/resources')return res.end(JSON.stringify({operationId:laterItem.operationId,
        attemptId:'later-attempt',catalogGeneration:laterItem.catalogGeneration,phase:'VALIDATED',resourcesReleased:true}));
      if(pagedCatalog&&path===laterPath+'/attempts')return res.end(JSON.stringify({items:[],nextAfter:null}));
      if(path.endsWith('/descriptor'))return res.end(JSON.stringify(descriptor));
      const graphs='/api/workbench/spaces/space/graphs';
      if(path===graphs||path.startsWith(graphs+'/')||path.includes('/graph-save-requests/')){
        const chunks=[];for await(const chunk of req)chunks.push(chunk);
        const body=chunks.length?JSON.parse(Buffer.concat(chunks).toString()):null;
        if(path===graphs&&req.method==='POST'){
          graphCurrent={graphId:'fixture-graph',revision:'0',title:body.title,graphJson:'{"nodes":[],"edges":[]}',editorStateJson:'{}',
            analysis:{status:'PARTIAL',diagnostics:[{code:'GRAPH_EMPTY'}]}};
          res.statusCode=201;return res.end(JSON.stringify({graphId:graphCurrent.graphId,requestId:body.requestId,resultRevision:'0'}));
        }
        if(path===graphs+'/fixture-graph')return res.end(JSON.stringify(graphCurrent));
        if(path===graphs+'/fixture-graph/plan-preview'){
          const draft=JSON.parse(body.graphJson);
          const nodes=draft.nodes.map(node=>({...node,validationAttempt:'verification',normalizedConfigJson:node.configJson,
            ports:[{portId:'in',direction:'INPUT'},{portId:'out',direction:'OUTPUT',fields:[{path:'temp',type:'FLOAT64',unit:'℃',meaning:'温度'}]}]}));
          for(const node of nodes){delete node.configJson;delete node.operatorType;}
          return res.end(JSON.stringify({graphId:'fixture-graph',saveId:body.saveId,revision:body.expectedRevision,inputFingerprint:digest,
            analysis:{status:'INVALID',nodes,plan:null,diagnostics:[{code:'SOURCE_TERMINAL_PATH_REQUIRED',severity:'ERROR',
              nodeId:nodes[0]?.nodeId??null,edgeId:null,portId:null,fieldPath:null}]}}));
        }
        if(path===graphs+'/fixture-graph/saves'){
          saveCalls++;graphSaveInput=body;
          const resultRevision=(BigInt(body.expectedRevision)+1n).toString();
          graphSave={operationId:'operation-'+resultRevision,saveId:body.saveId,graphId:'fixture-graph',expectedRevision:body.expectedRevision,phase:'COMMITTED',
            reason:null,waitingCode:null,resultRevision,analysisState:'INVALID'};
          graphCurrent={...graphCurrent,revision:resultRevision,title:body.title,graphJson:body.graphJson,editorStateJson:body.editorStateJson,
            analysis:{status:'INVALID',diagnostics:[],nodes:[],plan:null}};
          if(returnGraphSaveReceipt)return res.end(JSON.stringify(graphSave));
          res.statusCode=503;return res.end('{"code":"GRAPH_RESULT_UNKNOWN"}');
        }
        if(path.endsWith('/graph-save-requests/'+graphSave?.saveId))return res.end(JSON.stringify(graphSave));
        res.statusCode=404;return res.end('{"code":"GRAPH_NOT_FOUND"}');
      }
      const root='/api/workbench/spaces/space/preview-sessions';
      if(path===root&&req.method==='POST'){
        const chunks=[];for await(const chunk of req)chunks.push(chunk);const body=JSON.parse(Buffer.concat(chunks).toString());
        let session=requests.get(body.requestId);if(!session){const id=String(++count);session={sessionId:`session-${id}`,requestId:body.requestId,spaceId:'space',pageInstanceId:`page-${id}`,nodeId:`node-${id}`,packageDigest:digest,
          catalogGeneration:'1',sessionRevision:'1',deadlineMillis:String(Date.now()+600000),phase:'ACTIVE',resourceAccess:'READY',readOnly:false,contextKind:'PACKAGE_PREVIEW',persistedGraphRevision:null,
          resourceBase:`${pluginOrigin}/plugin/t06/space/grant-${id}/${'A'.repeat(43)}/`,pendingCode:null,closeReason:null};sessions.set(session.sessionId,session);requests.set(body.requestId,session);}
        return res.end(JSON.stringify(session));
      }
      const id=path.slice(root.length+1).split('/')[0],session=sessions.get(id);
      if(session&&path.endsWith('/configuration-checks')){
        const chunks=[];for await(const chunk of req)chunks.push(chunk);const body=JSON.parse(Buffer.concat(chunks).toString());
        delete body.configJson;return res.end(JSON.stringify({...body,sessionId:session.sessionId,configDigest:`sha256:${'b'.repeat(64)}`,
          profile:'wp01-preview-schema-1',status:'VALID',keyword:'',instancePointer:'',schemaPointer:''}));
      }
      if(session&&path.endsWith('/close')){session.phase='CLOSING';session.resourceAccess='CLOSING';session.resourceBase=null;session.sessionRevision='2';return res.end(JSON.stringify(session));}
      if(session&&failNextSessionQuery){failNextSessionQuery=false;res.statusCode=503;return res.end('{"code":"RESULT_UNKNOWN"}');}
      if(session)return res.end(JSON.stringify(session));
      res.statusCode=404;res.end('{"code":"SESSION_NOT_FOUND"}');
    });
  }}]}); await vite.listen();origin=`http://localhost:${vite.httpServer.address().port}`;
});
test.afterAll(async()=>{await vite?.close();for(const server of [plugin,third])if(server)await new Promise(resolve=>server.close(resolve));});

test('空间规则与算子目录共用筛选选择，分别按规则 ID 和安装身份读取',async({page},info)=>{
  await page.route('**/operator-access',route=>route.fulfill({json:{
    spaceId:'space',actorId:'editor',graphWrite:true,upload:false,manage:false
  }}));
  let directoryStatus=503;
  await page.route('**/graph-directory',route=>route.fulfill({status:directoryStatus,json:{
    items:['rule-A','rule-B'].map(graphId=>({graphId,title:'温度监测',revision:'7',analysisState:'PARTIAL'})),
    nextAfter:null
  }}));
  await page.route('**/graphs/rule-B',route=>route.fulfill({json:{
    graphId:'rule-B',title:'温度监测',revision:'7',graphJson:'{"nodes":[],"edges":[]}',editorStateJson:'{}',
    analysis:{status:'PARTIAL',diagnostics:[{code:'GRAPH_EMPTY'}]}
  }}));
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'规则编排',exact:true}).click();
  const rules=page.locator('.rule-directory .object-list');
  await expect(rules.getByRole('alert')).toContainText('读取失败');
  directoryStatus=403;
  await rules.getByRole('button',{name:'重试读取'}).click();
  await expect(rules.getByRole('alert')).toContainText('无权读取');
  directoryStatus=200;
  await rules.getByRole('button',{name:'刷新'}).click();
  await expect(rules.getByRole('button',{name:/温度监测/})).toHaveCount(2);
  await rules.getByRole('searchbox').fill('rule-B');
  await expect(rules.getByRole('button',{name:/温度监测/})).toHaveCount(1);
  await rules.screenshot({path:info.outputPath('rules.png')});
  await rules.getByRole('button',{name:/rule-B/}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 7');
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
  const catalog=page.locator('.catalog-panel .object-list');
  await catalog.getByRole('searchbox').fill('installed');
  await expect(catalog.getByRole('button',{name:/温度转换/})).toBeEnabled();
  await catalog.screenshot({path:info.outputPath('catalog.png')});
  await catalog.getByRole('button',{name:/温度转换/}).click();
  await expect(catalog.getByRole('button',{name:/温度转换/})).toHaveAttribute('aria-pressed','true');
  await page.route('**/catalog?limit=20',route=>route.fulfill({status:403,json:{code:'FORBIDDEN'}}));
  await page.getByRole('button',{name:'刷新目录'}).click();
  await expect(catalog.getByRole('alert')).toContainText('无权读取');
  await expect(catalog.getByRole('button',{name:/温度转换/})).toHaveCount(0);
});

test('run observation renders a captured mode report with its own business fields', async ({page}, testInfo) => {
  const operation = 'mode-operation';
  const scope = 'mode-scope';
  const run = {operationId:operation, runScope:scope, phase:'COMPLETED', graphRevision:'1'};
  const root = '/api/control/spaces/space/sample-starts';
  await page.route('**' + root + '/observations/' + operation + '/time', route => route.fulfill({json:{
    run, range:{startMillis:'0',endMillis:'60000'}, input:{admitted:7,settled:7,lanes:[],discarded:[]},
    calculation:{waitingFor:'TERMINAL',committedFrames:10,confirmedFrames:10,detailComplete:true,units:[]},
    capture:{capturedEffects:1,pendingEffects:0}, release:{confirmed:true,worker:'CLOSED',gate:'CLOSED',closedReferences:5,references:5},
  }}));
  const cell = value => ({data:{value}});
  const time = epochSeconds => ({data:{epochSeconds}});
  const eventPayload = JSON.stringify({value:{entityKey:cell('E1'),recordKind:'periodModeReport',
    quality:{flags:['PARTIAL']},eventTime:time('60'),payload:{data:{values:{
      periodId:cell('one-minute'),start:time('0'),end:time('60'),closedThrough:time('60'),
      idleMillis:cell('10000'),runningMillis:cell('25000'),faultMillis:cell('20000'),unknownMillis:cell('5000'),
      validMillis:cell('55000'),totalMillis:cell('60000'),validRatio:cell('0.91666667'),runningRatio:cell('0.41666667'),
    }}}}});
  await page.route('**' + root + '/results/' + operation + '/time/20', route =>
    route.fulfill({json:{runScope:scope,totalEffects:1,effects:[{effectId:'mode-effect',eventPayload}]}}));
  await page.route('**' + root + '/results/' + operation + '/time/delivery', route =>
    route.fulfill({json:{runScope:scope,targetId:null}}));

  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button', {name:'连接工作台'}).click();
  await page.getByRole('button', {name:'运行监控'}).click();
  await page.getByLabel('运行操作 ID').fill(operation);
  await page.getByRole('button', {name:'查询运行'}).click();
  const report = page.getByTestId('run-result');
  await expect(report).toHaveCount(1);
  for (const text of ['工况时长汇总', '10 s', '25 s', '20 s', '5 s', '55 s', '41.666667%', '部分覆盖', '已覆盖至']) {
    await expect(report).toContainText(text);
  }
  await expect(report.getByText('均值', {exact:true})).toHaveCount(0);
  await expect(report.getByRole('button', {name:'查看效果'})).toBeEnabled();
  await report.screenshot({path:testInfo.outputPath('mode-result.png')});
});

test('shift coverage displays unknown intervals and out-of-report duration separately', async ({page}, testInfo) => {
  const operation = 'shift-operation';
  const runScope = 'shift-scope';
  const root = '/api/control/spaces/space/sample-starts';
  await page.route('**' + root + '/observations/' + operation + '/time', route => route.fulfill({json:{
    run:{operationId:operation, runScope, phase:'COMPLETED', graphRevision:'1'},
    input:{admitted:20,settled:20,lanes:[],discarded:[]},
    calculation:{waitingFor:'TERMINAL',committedFrames:10,confirmedFrames:10,detailComplete:true,units:[]},
    capture:{capturedEffects:2,pendingEffects:0}, release:{confirmed:true,worker:'CLOSED',gate:'CLOSED',closedReferences:5,references:5},
  }}));
  const cell = (kind, value) => ({kind, data:{value}});
  const shift = (period, known, unknown, outside) => ({effectId:period, eventPayload:JSON.stringify({value:{
    entityKey:cell('text','M1'), recordKind:'periodQuantityReport', quality:{flags:['PARTIAL']}, payload:{data:{values:{
      periodId:cell('text',period), knownQuantity:cell('decimal',known), totalQuantity:{kind:'null',data:false},
      unit:cell('text','kWh'), unknownMillis:cell('int64',unknown), outsideReportMillis:cell('int64',outside),
    }}}}})});
  const effects = [shift('first','8.000000','0','28200000'), shift('second','25.000000','1200000','0')];
  await page.route('**' + root + '/results/' + operation + '/time/20', route =>
    route.fulfill({json:{runScope,totalEffects:effects.length,effects}}));
  await page.route('**' + root + '/results/' + operation + '/time/delivery', route =>
    route.fulfill({json:{runScope,targetId:null}}));

  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button', {name:'连接工作台'}).click();
  await page.getByRole('button', {name:'运行监控'}).click();
  await page.getByLabel('运行操作 ID').fill(operation);
  await page.getByRole('button', {name:'查询运行'}).click();

  const row = period => page.getByTestId('run-result').and(page.locator(`[data-effect-id="${period}"]`));
  const field = (period, key) => row(period).locator('dl > div').filter({has:page.getByText(key, {exact:true})}).locator('dd');
  await expect(field('first','未知时长')).toHaveText('0 s');
  await expect(field('first','报告范围外时长')).toHaveText('28200 s');
  await expect(field('second','未知时长')).toHaveText('1200 s');
  await expect(field('second','总用量')).toHaveText('未知');
  await expect(field('second','报告范围外时长')).toHaveCount(0);
  await page.getByRole('table').filter({has:page.getByTestId('run-result')})
    .screenshot({path:testInfo.outputPath('shift-coverage.png')});
});

test('导入界面按原文件上传，安装仅在查询到可用后展示成功',async({page})=>{
  const raw=Buffer.from('operator protocol fixture');
  let receipt,request,digestReceived,uploaded;
  await page.route('**/operator-access',r=>r.fulfill({json:{spaceId:'space',actorId:'publisher',upload:true,manage:false,graphWrite:false}}));
  await page.route('**/api/t02/uploads',r=>{
    const body=r.request().postDataJSON();
    receipt=body.identity;digestReceived=body.expectedDigest;
    return r.fulfill({status:202,json:{spaceId:'space',operationId:'source',uploadId:'upload'}});
  });
  await page.route('**/api/t02/spaces/space/operations/source/content',r=>{
    uploaded=r.request().postDataBuffer();
    return r.fulfill({json:{spaceId:'space',operationId:'source',uploadId:'upload',status:'SUCCEEDED',packageDigest:digestReceived}});
  });
  await page.route('**/api/t05/spaces/space/installations',r=>{
    request=r.request().postDataJSON();
    return r.fulfill({status:202,json:{spaceId:'space',operationId:'registration',packageState:'VALIDATING',packageDigest:digestReceived}});
  });
  await page.route('**/api/t05/spaces/space/requests/*',r=>r.fulfill({json:{
    spaceId:'space',operationId:'registration',packageState:'AVAILABLE',packageDigest:digestReceived}}));
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
  await page.getByRole('button',{name:'导入算子包'}).click();
  await page.getByLabel('选择本地算子包').setInputFiles({name:'example.zip',mimeType:'application/zip',buffer:raw});
  await page.getByRole('button',{name:'上传原包'}).click();
  await page.getByRole('button',{name:'提交校验与安装'}).click();
  await expect(page.getByText('安装结果待确认')).toBeVisible();
  expect(receipt).toMatchObject({actorId:'publisher',action:'PACKAGE_UPLOAD',spaceId:'space'});
  expect(uploaded).toEqual(raw);
  expect(request).toMatchObject({sourceOperationId:'source',packageDigest:digestReceived});
  await page.getByRole('button',{name:'查询原操作',exact:true}).click();
  await expect(page.getByText(/算子已可用/)).toBeVisible();
});

test('任意算子从上游契约选择字段，能撤销恢复且无上传权限不可导入',async({page})=>{
  await page.route('**/operator-access',r=>r.fulfill({json:{spaceId:'space',actorId:'editor',upload:false,manage:false,graphWrite:true}}));
  await page.route('**/graph-directory',r=>r.fulfill({json:{items:[],nextAfter:null}}));
  await page.route('**/configuration-schema',r=>{
    const id=new URL(r.request().url()).pathname.split('/').at(-2);
    const {sessionId,pageInstanceId,packageDigest}=sessions.get(id);
    return r.fulfill({json:{sessionId,pageInstanceId,packageDigest,schemaJson:JSON.stringify({
      type:'object',required:['inputField'],properties:{
        inputField:{type:'string',title:'待处理测点',description:'选择参与计算的字段',minLength:1}
      }})}});
  });
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'规则编排',exact:true}).click();
  await page.getByLabel('新规则名称').fill('字段选择验证');
  await page.getByRole('button',{name:'创建规则'}).click();
  const palette=page.getByRole('button',{name:'添加 温度转换'});
  await palette.click();await palette.click();
  const nodes=page.getByTestId('graph-node');
  await nodes.first().getByText('输出 out').dragTo(nodes.last().getByText('输入 in'));
  await expect(page.getByTestId('graph-edge')).toHaveCount(1);
  await nodes.last().getByRole('button',{name:'配置'}).click();
  await expect(page.getByText('选择参与计算的字段')).toBeVisible();
  const picker=page.getByLabel('为待处理测点选择上游字段');
  await expect(picker).toContainText('FLOAT64 · ℃');
  await picker.selectOption('temp');
  await page.getByRole('button',{name:'应用到节点'}).click();
  const show=async()=>{
    await nodes.last().locator('.graph-node-handle').click();
    return page.getByLabel('配置 JSON');
  };
  await expect(await show()).toHaveValue('{"inputField":"temp"}');
  await page.getByRole('button',{name:'撤销'}).click();
  await expect(await show()).toHaveValue('{}');
  await page.getByRole('button',{name:'重做'}).click();
  await expect(await show()).toHaveValue('{"inputField":"temp"}');
  await page.getByRole('button',{name:'导入',exact:true}).click();
  await expect(page.getByText(/无上传权限/)).toBeVisible();
  await expect(page.locator('input[type=file]')).toHaveCount(0);
});

test('rule canvas stages bundled configuration, connects stable ports and queries a lost save',async({page})=>{
  await page.route('**/operator-access',r=>r.fulfill({json:{spaceId:'space',actorId:'editor',upload:false,manage:false,graphWrite:true}}));
  saveCalls=0;
  await page.goto(origin);await page.getByLabel('空间 ID').fill('space');await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'规则编排'}).click({timeout:4000});
  await page.getByLabel('新规则名称').fill('工位温度');
  await page.getByRole('button',{name:'创建规则'}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 0');
  const palette=page.getByRole('button',{name:'添加 温度转换'});
  await palette.dragTo(page.getByTestId('graph-canvas'),{targetPosition:{x:110,y:90}});
  await palette.click();
  const nodes=page.getByTestId('graph-node');await expect(nodes).toHaveCount(2);
  await nodes.first().getByRole('button',{name:'配置'}).click();
  const frame=page.frameLocator('iframe[title="算子配置页面"]');
  // iframe 的输入框早于 INIT 可见。先核对宿主已收到 INIT_ACK，防止初始化覆盖本次输入。
  await expect(page.getByRole('button',{name:'应用到节点'})).toBeEnabled();
  await frame.getByLabel('精确系数').fill('0.01');
  await frame.getByRole('button',{name:'应用修改'}).click();
  await expect(frame.getByLabel('精确系数')).toHaveValue('0.01');
  await page.getByRole('button',{name:'应用到节点'}).click();
  await expect(page.getByRole('dialog',{name:'节点配置'})).toHaveCount(0);
  await page.getByRole('button',{name:'预览计划'}).click();
  await expect(page.getByText('SOURCE_TERMINAL_PATH_REQUIRED')).toBeVisible();
  await nodes.first().getByRole('button',{name:'输出 out'}).click();
  await nodes.nth(1).getByRole('button',{name:'输入 in'}).click();
  await expect(page.getByTestId('graph-edge')).toHaveCount(1);
  await page.getByRole('button',{name:'保存草稿'}).click();
  await expect(page.getByText('保存结果待确认',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'查询原保存'}).click();
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1');
  expect(saveCalls).toBe(1);
  const draft=JSON.parse(graphSaveInput.graphJson);
  expect(JSON.parse(draft.nodes[0].configJson)).toEqual({factor:'0.01',large:'9223372036854775807',nullable:null});
  expect(draft.edges).toEqual([{edgeId:expect.any(String),from:{nodeId:draft.nodes[0].nodeId,portId:'out'},
    to:{nodeId:draft.nodes[1].nodeId,portId:'in'}}]);
});

test('a late save receipt advances the baseline while Chrome retains newer edits',async({page,browser})=>{
  await page.route('**/operator-access',r=>r.fulfill({json:{spaceId:'space',actorId:'editor',upload:false,manage:false,graphWrite:true}}));
  saveCalls=0;returnGraphSaveReceipt=true;
  try {
    await page.goto(origin);await page.getByLabel('空间 ID').fill('space');
    await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
    await page.getByRole('button',{name:'连接工作台'}).click();
    await page.getByRole('button',{name:'规则编排'}).click();
    await page.getByLabel('新规则名称').fill('工位温度');
    await page.getByRole('button',{name:'创建规则'}).click();
    const result=await editBeforeSaveResponse(page,{submittedTitle:'首次提交的名称',localTitle:'回执到达前的新名称',
      baseRevision:'0',resultRevision:'1'});
    expect(graphCurrent.title).toBe(result.submittedTitle);
    await page.getByRole('button',{name:'保存草稿',exact:true}).click();
    await expect(page.getByTestId('graph-revision')).toHaveText('修订 2');
    await expect(page.getByText('有未保存修改',{exact:true})).toHaveCount(0);
    expect(saveCalls).toBe(2);
    expect(graphSaveInput).toMatchObject({expectedRevision:result.resultRevision,title:result.localTitle});
    expect(graphSaveInput.saveId).not.toBe(result.saveId);
    expect(graphCurrent.title).toBe(result.localTitle);
    console.log(JSON.stringify({scenario:'A03-S12-02',scope:'Chrome with HTTP fixture',browser:browser.version(),
      ...result,nextExpectedRevision:graphSaveInput.expectedRevision,finalRevision:graphCurrent.revision,writes:saveCalls}));
  } finally {
    returnGraphSaveReceipt=false;
  }
});

test('精确版本仅允许上架项加入画布，刷新推荐后保留原节点',async({page})=>{
  const packages=['PENDING_REVIEW','LISTED','RECOMMENDED','RESTRICTED'].map((selection,i)=>({
    ...item,operationId:'version-'+i,packageDigest:'sha256:'+String(i).repeat(64),
    packageVersion:'1.0.'+i,displayName:'均温 '+i,selection
  }));
  await page.route('**/operator-access',route=>route.fulfill({json:{
    spaceId:'space',actorId:'editor',upload:false,manage:false,graphWrite:true
  }}));
  await page.route('**/catalog?limit=20',route=>route.fulfill({json:{items:packages,nextAfter:null}}));
  await page.route('**/catalog/*/descriptor',route=>{
    const selected=packages.find(p=>route.request().url().endsWith('/'+p.packageDigest+'/descriptor'));
    return route.fulfill({json:{...descriptor,packageVersion:selected.packageVersion,packageDigest:selected.packageDigest}});
  });
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  const canvas=page.getByRole('button',{name:'规则编排',exact:true});
  await canvas.click();
  await page.getByLabel('新规则名称').fill('版本切换');
  await page.getByRole('button',{name:'创建规则'}).click();
  const palette=page.locator('.graph-package');
  await expect(palette).toHaveCount(2);
  await expect(palette.nth(1)).toContainText('1.0.2');
  await expect(palette.nth(1)).toContainText('推荐');
  await palette.nth(1).click();
  await expect(page.getByTestId('graph-node')).toContainText('均温 2');

  packages[1].selection='RECOMMENDED';
  packages[2].selection='RESTRICTED';
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
  await page.getByRole('button',{name:'刷新目录'}).click();
  await expect(page.locator('.operator-card').filter({hasText:'均温 2'})).toContainText('禁止新引用');
  await canvas.click();
  await expect(palette).toHaveCount(1);
  await expect(palette).toContainText('1.0.1');
  await expect(page.getByTestId('graph-node')).toContainText('均温 2');
});

test('retained catalog displays revalidation states and blocks new preview until available',async({page})=>{
  try {
    for(const [state,label] of [['UPLOADED','等待重验'],['VALIDATING','验证中'],['REJECTED','验证未通过']]) {
      item.state=state;
      await page.goto(origin);await page.getByLabel('空间 ID').fill('space');await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
      await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
      const card=page.getByRole('button',{name:'温度转换'});
      await expect(card).toContainText(label);await expect(card).toBeDisabled();
      await expect(page.locator('iframe')).toHaveCount(0);
    }
  } finally {item.state='AVAILABLE';}
});

test('refresh verifies a selected later-page package by its installation identity',async({page})=>{
  await page.route('**/operator-access',r=>r.fulfill({json:{spaceId:'space',actorId:'manager',upload:false,manage:true,graphWrite:false}}));
  pagedCatalog=true;
  try {
    await page.goto(origin);await page.getByLabel('空间 ID').fill('space');await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
    await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
    await page.getByRole('button',{name:'加载更多'}).click();
    await page.getByRole('button',{name:'管理',exact:true}).nth(1).click();
    const manager=page.getByRole('region',{name:'算子包管理'});
    await expect(manager.getByText('目录代次 1')).toBeVisible();
    laterItem.state='DISABLED';laterItem.catalogGeneration='2';
    await page.getByRole('button',{name:'刷新目录'}).click();
    await expect(manager.getByText('目录代次 2')).toBeVisible({timeout:4000});
    await manager.getByLabel('操作原因').fill('原包重新审核');
    await manager.getByRole('checkbox').check();
    await expect(manager.getByRole('button',{name:'禁用算子包'})).toBeDisabled();
    await expect(manager.getByRole('button',{name:'重验并启用'})).toBeEnabled();
    const selectedSnapshot='**/api/t05/spaces/space/installations/installed-later';
    await page.route(selectedSnapshot,route=>route.fulfill({status:503,json:{code:'RESULT_UNKNOWN'}}));
    const unavailable=page.waitForResponse(response=>response.url().endsWith('/installations/installed-later')&&response.status()===503);
    await page.getByRole('button',{name:'刷新目录'}).click();
    await unavailable;
    await expect(manager.getByRole('status')).toHaveText('当前目录代次待确认。可刷新目录或查询原请求。');
    await expect(manager.getByRole('button',{name:'重验并启用'})).toBeDisabled();
    await expect(manager.getByTestId('validation-resources')).toBeVisible();
    await page.unroute(selectedSnapshot);
    laterItem.state='REMOVED';laterItem.catalogGeneration='3';
    await page.getByRole('button',{name:'刷新目录'}).click();
    await expect(manager.getByText('目录代次 3')).toBeVisible();
    await expect(manager.getByRole('button',{name:'重验并启用'})).toBeDisabled();
    await expect(manager.getByRole('button',{name:'按原请求查询'})).toBeVisible();
  } finally {pagedCatalog=false;laterItem.state='AVAILABLE';laterItem.catalogGeneration='1';}
});

test('host blocks ordinary iframe navigation to a third origin before any request',async({page})=>{
  await page.goto(origin);await page.getByLabel('空间 ID').fill('space');await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();await page.getByRole('button',{name:'温度转换'}).click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  await page.evaluate(()=>{window.blockedFrames=0;addEventListener('securitypolicyviolation',event=>{if(event.effectiveDirective==='frame-src')window.blockedFrames++;});});
  await page.frameLocator('iframe[title="算子配置页面"]').locator('#help').click();
  await expect.poll(()=>page.evaluate(()=>window.blockedFrames),{timeout:2000}).toBeGreaterThan(0);
  expect(thirdRequests).toBe(0);
});

test('Vue workbench opens actual custom page, stages exact values and reloads with a fresh page',async({page})=>{
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('space');await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
  await expect(page.getByRole('heading',{name:'算子目录'})).toBeVisible();
  await page.getByRole('button',{name:'温度转换'}).click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  const frame=page.frameLocator('iframe[title="算子配置页面"]');
  await frame.locator('#factor').fill('0.000000000000000001');await frame.locator('#apply').click();
  await expect(page.getByTestId('draft-json')).toContainText('9223372036854775807');
  await expect(page.getByTestId('draft-json')).toContainText('0.000000000000000001');
  await expect(page.getByText('配置已暂存于本页',{exact:true})).toBeVisible();
  await frame.locator('#validate').click();await expect(frame.locator('#validation')).toHaveText('VALID');
  const first=[...sessions.values()].at(-1).pageInstanceId;
  await page.getByRole('button',{name:'重新加载页面'}).click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  await expect(frame.locator('#factor')).toHaveValue('0.000000000000000001');
  expect([...sessions.values()].at(-1).pageInstanceId).not.toBe(first);
  // Sanitized protocol fixture only; never enable screenshots for real credentials/resources.
  await mkdir('../evidence/t06/browser',{recursive:true});
  await page.screenshot({path:'../evidence/t06/browser/vue-preview-fixture.png',fullPage:true});
  await page.getByRole('button',{name:'关闭预览',exact:true}).click();
  await expect(page.locator('iframe[title="算子配置页面"]')).toHaveCount(0);
  await expect(page.getByText('关闭已请求，等待服务确认').first()).toBeVisible();
  await expect(page.getByText('规则保存成功')).toHaveCount(0);
  expect(seenCredentials.every(value=>value==='')).toBe(true);
  expect(await page.evaluate(()=>Object.keys(localStorage))).toEqual([]);
});

test('poll failure retires the frame and recovery uses a fresh page with the host draft',async({page})=>{
  await page.goto(origin);await page.getByLabel('空间 ID').fill('space');await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理',exact:true}).click();await page.getByRole('button',{name:'温度转换'}).click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  const frame=page.frameLocator('iframe[title="算子配置页面"]');
  await frame.locator('#factor').fill('0.000000000000000003');await frame.locator('#apply').click();
  const old=[...sessions.values()].at(-1);failNextSessionQuery=true;
  await expect(page.getByRole('button',{name:'查询原操作'})).toBeVisible({timeout:6000});
  await expect(page.locator('iframe[title="算子配置页面"]')).toHaveCount(0);
  await page.getByRole('button',{name:'查询原操作'}).click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  await expect(frame.locator('#factor')).toHaveValue('0.000000000000000003');
  const fresh=[...sessions.values()].at(-1);
  expect(fresh.sessionId).not.toBe(old.sessionId);expect(fresh.pageInstanceId).not.toBe(old.pageInstanceId);
  expect(old.phase).toBe('CLOSING');
});

test('退出释放预览并停止轮询，后退不恢复插件或目录',async({page})=>{
  await page.clock.install();
  await page.goto(origin+'/?view=home&space=space');
  await page.getByLabel('测试访问凭据').fill('U'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
  await page.getByRole('button',{name:'算子管理'}).click();
  await page.getByRole('button',{name:'温度转换'}).click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  const session=[...sessions.values()].at(-1);
  const close=page.waitForResponse(response=>response.url().endsWith('/'+session.sessionId+'/close')
    &&response.request().method()==='POST');
  await page.getByRole('button',{name:'退出工作台'}).click();
  expect((await close).status()).toBe(200);
  expect(session.phase).toBe('CLOSING');
  const reads=[];
  page.on('request',request=>{if(request.url().includes('/api/'))reads.push(request.url());});
  await page.goBack();
  await page.clock.fastForward(30000);
  await expect(page.locator('#credential')).toHaveValue('');
  await expect(page.locator('iframe,.catalog-panel')).toHaveCount(0);
  expect(reads).toEqual([]);
});
