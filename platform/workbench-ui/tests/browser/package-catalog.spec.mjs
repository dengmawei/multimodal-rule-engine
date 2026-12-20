import {test,expect} from '@playwright/test';
import {readFile} from 'node:fs/promises';
import {createServer} from 'vite';

// 身份、固定配置与连线取自离线验收基线。展示文案、审核与验证结果均为可变协议样本。
const plan=JSON.parse(await readFile(new URL('../../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json',import.meta.url)));
const guides=JSON.parse(await readFile(new URL('../../src/catalog/group-temperature-guide.json',import.meta.url)));
const samples={
  input:['数据输入','将设备读数映射到模板测点。','需要已授权的数据流和测点快照。','fieldPath','读数字段'],
  associate:['成员关联','为每台泵保留最近读数，成员到齐后发出集合。','同一机组内的成员必须全部有效。','validForMillis','有效期（毫秒）'],
  mean:['集合均值','按成员等权计算温度均值。','只接收成员集合，每台泵计一次。','valueField','温度字段'],
  output:['结果输出','把每个计算结果发送至指定目标。','需要目标绑定修订和写入授权。','ruleVersion','规则版本']
};
const entries=Object.entries(plan.nodes);
const ports=id=>plan.edges.flatMap(({from,to})=>{
  if(from.nodeId===id)return [{portId:from.portId,direction:'OUTPUT'}];
  if(to.nodeId===id)return [{portId:to.portId,direction:'INPUT'}];
  return [];
});
const nodes=entries.map(([nodeId,n])=>({nodeId,packageDigest:n.digest,catalogGeneration:String(n.generation),
  operatorType:n.operatorType,configJson:JSON.stringify(n.config)}));
function catalog(){
  return entries.map(([id,n])=>({
    operationId:id,displayName:samples[id][0],packageId:n.packageId,packageVersion:n.packageVersion,
    packageDigest:n.digest,catalogGeneration:String(n.generation),operatorType:n.operatorType,state:'AVAILABLE',
    selection:'RECOMMENDED'
  }));
}

let vite,origin,pluginOrigin,items,role,broken,sessions,changes,pluginHeaders,previews;
function descriptor(item){
  const [id]=entries.find(([,n])=>n.packageId===item.packageId);
  const [,description,condition,key]=samples[id];
  return {packageFormatVersion:'1.1-candidate',packageId:item.packageId,packageVersion:broken?'other':item.packageVersion,
    operatorType:item.operatorType,...(guides[item.packageDigest]?{}:{description,annotations:{'gewu:applicability':condition,
      'gewu:ports':JSON.stringify(ports(id)),'gewu:example':JSON.stringify({[key]:plan.nodes[id].config[key]})}}),
    compatibility:{frontendBridgeMajor:1,javaRelease:17,backendSdkMajor:1,contractProfile:'wp01-candidate-1'},
    frontend:{mode:'iframe',entry:'frontend/index.html',previewContextProfile:'PACKAGE_PREVIEW_V1',requestedCapabilities:['config.validate']}};
}
function schema(item){
  const [id,n]=entries.find(([,n])=>n.packageId===item.packageId);
  const [,,,key,title]=samples[id];
  const rule={type:'string',title,default:n.config[key],minLength:1,examples:[n.config[key]]};
  if(id==='associate')Object.assign(rule,{type:'integer',minimum:1,maximum:60000,default:9000});
  return JSON.stringify({type:'object',required:[key],properties:{[key]:rule}});
}
async function fixture(req,res,next){
  const path=req.url.split('?')[0];
  const send=(json,status=200)=>{
    res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});
    res.end(JSON.stringify(json));
  };
  if(path==='/workbench-runtime.json')return send({pluginOrigin});
  if(path.startsWith('/plugin/t06/')){
    pluginHeaders.push([req.headers.authorization,req.headers.cookie,req.headers.referer]);
    res.writeHead(200,{'Content-Type':'text/html','Content-Security-Policy':"default-src 'none'; script-src 'unsafe-inline'; frame-ancestors "+origin});
    return res.end(`<script>
      const allowed=${JSON.stringify(origin)};
      addEventListener('message',event=>{
        if(event.origin!==allowed||event.source!==parent||event.data.type!=='INIT')return;
        parent.postMessage({...event.data,type:'INIT_ACK',payload:{}},allowed);
      });
      parent.postMessage({type:'READY',payload:{bridgeVersions:['1'],requiredCapabilities:[],optionalCapabilities:[]}},allowed);
    </script>`);
  }
  if(!path.startsWith('/api/'))return next();
  if(req.headers.authorization!=='Bearer '+'X'.repeat(40))return send({code:'FORBIDDEN'},403);
  const chunks=[];
  for await(const chunk of req)chunks.push(chunk);
  const body=chunks.length?JSON.parse(Buffer.concat(chunks).toString()):null;
  if(path.endsWith('/catalog'))return send({items,nextAfter:null});
  if(path.endsWith('/operator-access'))return role==='offline'?send({code:'RESULT_UNKNOWN'},503):
    send({spaceId:'plant-a',actorId:role,graphWrite:role==='editor',manage:role==='manager',upload:false});
  if(path.endsWith('/descriptor'))return send(descriptor(items.find(i=>i.packageDigest===path.split('/').at(-2))));
  if(path.includes('/versions/')&&role==='manager'){
    changes.push(path);
    const action=path.split('/').at(-1);
    const item=items.find(i=>i.packageDigest===path.split('/').at(-3));
    item.selection={LIST:'LISTED',RECOMMEND:'RECOMMENDED',RESTRICT:'RESTRICTED'}[action];
    return send({actorId:role,requestId:body.requestId,operatorType:item.operatorType,digest:item.packageDigest,
      catalogGeneration:body.expectedGeneration,validationAttemptId:'check',action,reason:body.reason});
  }
  if(path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
  const analysis=rows=>({status:'PARTIAL',diagnostics:[],nodes:rows.map(row=>{
    const [id,n]=entries.find(([,n])=>n.operatorType===row.operatorType);
    return {...row,normalizedConfigJson:row.configJson,validationAttempt:row.packageDigest===n.digest?n.validationAttempt:'check-9',ports:ports(id)};
  })});
  if(path.endsWith('/graphs/group'))return send({graphId:'group',title:'机组实时均温',revision:'7',editorStateJson:'{}',
    graphJson:JSON.stringify({nodes,edges:plan.edges}),analysis:analysis(nodes)});
  if(path.endsWith('/plan-preview')){
    const draft=JSON.parse(body.graphJson);
    previews.push(draft);
    return send({graphId:'group',revision:'7',inputFingerprint:items[0].packageDigest,saveId:body.saveId,analysis:analysis(draft.nodes)});
  }
  if(path.endsWith('/preview-sessions')){
    const sessionId='preview-'+(sessions.size+1);
    const session={...body,expectedGeneration:undefined,sessionId,nodeId:'preview',spaceId:'plant-a',pageInstanceId:sessionId,
      catalogGeneration:body.expectedGeneration,deadlineMillis:String(Date.now()+120000),sessionRevision:'1',phase:'ACTIVE',
      resourceAccess:'READY',readOnly:false,contextKind:'PACKAGE_PREVIEW',persistedGraphRevision:null,resourceBase:pluginOrigin+'/plugin/t06/fixture/'};
    sessions.set(sessionId,session);
    return send(session);
  }
  if(path.includes('/preview-sessions/')){
    const session=sessions.get(path.split('/')[6]);
    const {pageInstanceId,sessionId,packageDigest}=session;
    if(path.endsWith('/configuration-schema'))return send({sessionId,pageInstanceId,packageDigest,
      schemaJson:schema(items.find(i=>i.packageDigest===packageDigest))});
    if(path.endsWith('/configuration-checks'))return send({...body,configJson:undefined,sessionId,configDigest:packageDigest,
      profile:'wp01-preview-schema-1',status:'VALID',keyword:'',instancePointer:'',schemaPointer:''});
    if(path.endsWith('/close'))Object.assign(session,{phase:'CLOSED',resourceAccess:'CLOSED',resourceBase:null,sessionRevision:'2'});
    return send(session);
  }
  if(path.includes('/installations/')){
    const item=items.find(i=>i.operationId===path.split('/')[6]);
    if(path.endsWith('/attempts'))return send({items:[],nextAfter:null});
    if(path.endsWith('/resources'))return send({operationId:item.operationId,attemptId:'check',catalogGeneration:item.catalogGeneration,
      phase:'VALIDATED',resourcesReleased:true});
    return send({...item,spaceId:'plant-a',packageState:item.state});
  }
  if(req.method!=='GET')changes.push(path);
  return send({code:'FORBIDDEN'},403);
}
test.beforeAll(async()=>{
  // 默认回环端口。代理复验只允许指定本机端口，管理和插件的主机名仍须隔离。
  const port=Number(process.env.CATALOG_FIXTURE_PORT||0);
  vite=await createServer({server:{host:'127.0.0.1',port,strictPort:true,hmr:false},
    plugins:[{name:'package-catalog-fixture',configureServer(server){server.middlewares.use(fixture);}}]});
  await vite.listen();
  const actual=vite.httpServer.address().port;
  origin='http://localhost:'+Number(process.env.CATALOG_MANAGEMENT_PORT||actual);
  pluginOrigin='http://127.0.0.1:'+Number(process.env.CATALOG_PLUGIN_PORT||actual);
});
test.beforeEach(()=>{
  items=catalog();role='editor';broken=false;sessions=new Map();changes=[];pluginHeaders=[];previews=[];
});
test.afterAll(async()=>{await vite?.close();});

async function submitCredentials(page){
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('plant-a');
  await page.getByLabel('测试访问凭据').fill('X'.repeat(40));
  await page.getByRole('button',{name:'连接工作台'}).click();
}
async function connect(page){
  await submitCredentials(page);
  await expect(page.getByRole('navigation')).toBeVisible();
  await button(page,role==='editor'?'规则编排':'算子管理').click();
}
async function openDraft(page){
  await connect(page);
  await page.getByLabel('规则 ID',{exact:true}).fill('group');
  await page.getByRole('button',{name:'打开规则',exact:true}).click();
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
  await page.getByRole('button',{name:'算子管理',exact:true}).click();
}
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const card=(page,name)=>page.locator('.operator-card').filter({hasText:name});
const overflow=page=>page.evaluate(()=>document.documentElement.scrollWidth-document.documentElement.clientWidth);

test('五份构建材料按精确摘要展示声明，端口与独立规划基线逐项对照',async({page},info)=>{
  items=Object.entries(guides).map(([digest,g],i)=>{
    const row=catalog().find(row=>row.packageId===g.packageId);
    return {...row,operationId:'package-'+i,packageDigest:digest,packageVersion:g.packageVersion,
      selection:g.packageId==='set-mean'&&g.packageVersion==='1.0.0'?'LISTED':'RECOMMENDED'};
  });
  await connect(page);
  await button(page,'算子管理').click();
  for(const [i,item] of items.entries()){
    const [id]=entries.find(([,n])=>n.packageId===item.packageId);
    await page.locator('.operator-card').nth(i).click();
    const panel=page.getByRole('region',{name:'包声明'});
    await expect(panel).toContainText(guides[item.packageDigest].description);
    await expect(panel).toContainText(item.packageVersion);
    await expect(panel.locator('.port-map code')).toHaveText(ports(id).map(port=>port.portId));
    await panel.getByText('查看配置示例').click();
    await expect(panel.getByLabel('配置示例 JSON')).toHaveValue(JSON.stringify(guides[item.packageDigest].example,null,2));
    await panel.getByText('查看配置示例').click();
  }
  expect(sessions.size).toBe(5);
  await page.evaluate(()=>window.scrollTo(0,0));
  await page.screenshot({path:info.outputPath('package-guides.png')});
});

for(const [width,height] of [[1920,1080],[1440,900],[1366,768],[1024,768],[390,844]]){
  test('目录声明、精确引用、节点定位与返回 '+width,async({page},info)=>{
    await page.setViewportSize({width,height});
    await connect(page);
    await button(page,'算子管理').click();
    for(const [id,n] of entries){
      const [name,purpose,condition,,title]=samples[id];
      await card(page,name).click();
      const details=page.getByRole('region',{name:'包声明'});
      await expect(details).toContainText(purpose);
      await expect(details).toContainText(condition);
      await expect(page.getByLabel(title,{exact:true})).toBeVisible();
      for(const port of ports(id))await expect(details.locator('.port-map')).toContainText(port.portId);
      await details.getByText('精确包引用与宿主要求').click();
      await expect(details).toContainText(n.digest);
      await details.getByText('精确包引用与宿主要求').click();
      await details.getByText('查看配置示例').click();
      await expect(details.getByLabel('配置示例 JSON')).toHaveValue(JSON.stringify({[samples[id][3]]:n.config[samples[id][3]]},null,2));
      await details.getByText('查看配置示例').click();
      expect(await overflow(page)).toBe(0);
    }
    await button(page,'规则编排').click();
    await page.getByLabel('规则 ID',{exact:true}).fill('group');
    await button(page,'打开规则').click();
    await expect(page.getByTestId('graph-node')).toHaveCount(4);
    await button(page,'算子管理').click();
    await page.getByLabel('搜索算子').fill('member-association');
    await expect(page.locator('.operator-card')).toHaveCount(1);
    await card(page,'成员关联').click();
    await expect(page.getByText('草稿节点 associate 的当前解析')).toBeVisible();
    const field=page.getByLabel('有效期（毫秒）',{exact:true});
    await expect(field).toHaveValue('9000');
    await page.getByText('查看配置示例').click();
    await page.getByLabel('配置示例 JSON').fill('{"a":1,"a":2}');
    await button(page,'用示例替换预览配置').click();
    await expect(page.getByRole('alert')).toContainText('重复字段');
    await button(page,'还原示例').click();
    await button(page,'用示例替换预览配置').click();
    await expect(field).toHaveValue('15000');
    await field.fill('20000');
    await expect(page.getByTestId('draft-json')).toContainText('20000');
    await page.getByLabel('搜索算子').clear();
    if(width===390)await page.locator('.catalog-main').evaluate(el=>el.scrollIntoView());
    else await page.evaluate(()=>window.scrollTo(0,0));
    await page.screenshot({path:info.outputPath('declaration-'+width+'.png')});
    if(width===390){
      await button(page,'返回目录列表').click();
      await expect(page.getByLabel('搜索算子')).toBeFocused();
    }
    await button(page,'草稿引用清单 · 4').click();
    const list=page.getByRole('region',{name:'草稿引用清单'});
    for(const [id,n] of entries){
      const row=list.locator('[data-node-id="'+id+'"]');
      for(const value of [n.digest,n.validationAttempt,n.packageVersion,'目录代次 1'])await expect(row).toContainText(value);
    }
    await page.getByLabel('查找草稿引用').fill('associate');
    await expect(list.locator('article')).toHaveCount(1);
    await button(page,'定位节点').click();
    const handle=page.locator('.graph-node-selected .graph-node-handle');
    await expect(handle).toHaveText('成员关联');
    await expect(handle).toBeFocused();
    await expect(handle).toBeInViewport();
    await expect(page.getByLabel('配置 JSON')).toHaveValue(nodes[1].configJson);
    await button(page,'查看草稿引用清单').click();
    await expect(list).toBeVisible();
    expect(await overflow(page)).toBe(0);
    expect(changes).toEqual([]);
  });
}

test('推荐版改变和禁用新引用不替换原节点，确认时重查，摘要失配可定位',async({page},info)=>{
  await openDraft(page);
  await card(page,'集合均值').click();
  await button(page,'带入规则编排').click();
  const old=items[2];
  old.selection='RESTRICTED';
  items.push({...old,packageVersion:'1.0.1',operationId:'mean-next',catalogGeneration:'9',
    packageDigest:'sha256:'+'d'.repeat(64),selection:'RECOMMENDED'});
  await button(page,'加入当前规则').click();
  await expect(page.getByRole('alert')).toContainText('禁止新引用');
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
  await button(page,'取消').click();
  await button(page,'算子管理').click();
  await button(page,'刷新目录').click();
  await expect(card(page,'1.0.1')).toContainText('推荐版本');
  await button(page,'草稿引用清单 · 4').click();
  const row=page.getByRole('region',{name:'草稿引用清单'}).locator('[data-node-id="mean"]');
  await expect(row).toContainText('禁止新引用');
  await expect(row).toContainText(old.packageDigest);
  await card(page,'1.0.1').click();
  await button(page,'带入规则编排').click();
  await expect(button(page,'添加 集合均值 v1.0.0')).toHaveCount(0);
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
  await button(page,'加入当前规则').click();
  await expect(page.getByTestId('graph-node')).toHaveCount(5);
  await expect.poll(()=>previews.at(-1)?.nodes.length).toBe(5);
  expect(previews.at(-1).nodes.slice(0,4)).toEqual(nodes);
  expect(previews.at(-1).nodes[4]).toMatchObject({packageDigest:items[4].packageDigest,catalogGeneration:'9',operatorType:old.operatorType});
  await button(page,'查看草稿引用清单').click();
  items[2]={...old,packageDigest:'sha256:'+'e'.repeat(64)};
  await button(page,'刷新目录').click();
  await expect(row).toContainText(/未找到原摘要|包摘要不符/);
  for(const value of ['1.0.0','目录代次 1',old.packageDigest])await expect(row).toContainText(value);
  await page.getByLabel('查找草稿引用').fill('set-mean');
  await page.evaluate(()=>window.scrollTo(0,0));
  await page.screenshot({path:info.outputPath('version-drift.png')});
  await row.getByRole('button',{name:'定位节点'}).click();
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','mean');
  expect(new URL(page.url()).searchParams.get('node')).toBe('mean');
  await expect(page.locator('.graph-node-selected .graph-node-handle')).toHaveText(old.operatorType);
  await expect(button(page,'设置参数')).toBeDisabled();
  expect(changes).toEqual([]);
});

test('空间授权不可用时禁止进入目录、读取包或发起管理操作',async({page})=>{
  role='offline';
  const reads=[];
  page.on('request',request=>{
    const path=new URL(request.url()).pathname;
    if(path.startsWith('/api/')&&!path.endsWith('/operator-access'))reads.push(path);
  });
  await submitCredentials(page);
  await expect(page.getByRole('alert')).toContainText('RESULT_UNKNOWN');
  await expect(page.locator('nav,.catalog-panel,.catalog-main')).toHaveCount(0);
  await expect(page.getByLabel('操作原因')).toHaveCount(0);
  expect(sessions.size).toBe(0);
  expect(changes).toEqual([]);
  expect(reads).toEqual([]);
});

for(const actor of ['reader','manager']){
  test('验证拒绝与管理权限 · '+actor,async({page})=>{
    role=actor;
    items[0].selection='PENDING_REVIEW';
    Object.assign(items[1],{state:'REJECTED',selection:null});
    items[2].selection='RESTRICTED';
    await connect(page);
    for(const denied of ['待审核','验证未通过','禁止新引用'])await expect(card(page,denied)).toBeDisabled();
    await button(page,'管理').nth(1).click();
    await expect(page.getByRole('region',{name:'算子包管理'})).toContainText('验证未通过');
    expect(sessions.size).toBe(0);
    await button(page,'管理').last().click();
    if(actor==='manager'){
      await page.getByLabel('操作原因').fill('版本复核');
      await page.getByRole('checkbox').check();
      await expect(button(page,'设为推荐版本')).toHaveCount(0);
      await button(page,'禁用算子包').click();
      await expect(page.getByTestId('management-operation')).toContainText('FORBIDDEN');
      expect(changes).toHaveLength(1);
    }else{
      await expect(button(page,'禁用算子包')).toHaveCount(0);
      await expect(page.getByLabel('操作原因')).toHaveCount(0);
      expect(changes).toEqual([]);
    }
  });
}

test('授权管理员按原代次审核上架、推荐和限制新引用',async({page})=>{
  role='manager';
  items[0].selection='PENDING_REVIEW';
  await connect(page);
  await button(page,'管理').first().click();
  for(const [action,state] of [['审核并上架','已上架'],['设为推荐版本','推荐版本'],['禁止新引用','禁止新引用']]){
    await expect(button(page,action)).toBeDisabled();
    await page.getByLabel('操作原因').fill('空间版本调整');
    await page.getByRole('checkbox').check();
    await button(page,action).click();
    await expect(page.getByTestId('management-operation')).toContainText('服务端已确认接纳');
    await expect(card(page,'数据输入')).toContainText(state);
  }
  expect(changes.map(path=>path.split('/').at(-1))).toEqual(['LIST','RECOMMEND','RESTRICT']);
  await expect(card(page,'数据输入')).toBeDisabled();
});

test('清单身份失配不创建会话，隔离插件不携带管理身份',async({page})=>{
  await connect(page);
  await button(page,'算子管理').click();
  broken=true;
  await card(page,'集合均值').click();
  await expect(page.getByRole('alert')).toContainText('声明与目录身份不符');
  expect(sessions.size).toBe(0);
  broken=false;
  await card(page,'集合均值').click();
  await button(page,'打开自定义页面').click();
  await expect(page.getByText('页面已就绪',{exact:true})).toBeVisible();
  const frame=page.locator('iframe');
  await expect(frame).toHaveAttribute('sandbox','allow-scripts allow-same-origin');
  expect(new URL(await frame.getAttribute('src')).origin).toBe(pluginOrigin);
  expect(pluginHeaders).toEqual([[undefined,undefined,undefined]]);
  expect(await frame.evaluate(f=>f.contentDocument)).toBeNull();
  await button(page,'关闭预览').click();
  await expect(frame).toHaveCount(0);
});
