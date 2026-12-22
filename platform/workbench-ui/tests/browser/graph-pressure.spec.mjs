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
function analysis(graph){
  const ports={
    in:[output('reading','INPUT','pressure','DECIMAL','MPa',['inlet','outlet'])],
    out:[output('reading','INPUT','pressure','DECIMAL','MPa',['inlet','outlet'])],
    pair:[input('inlet','INPUT','pressure','DECIMAL(8,2)','MPa'),input('outlet','INPUT','pressure','DECIMAL(8,2)','MPa'),
      output('difference','ROW','delta','DECIMAL','MPa',[]),output('paired','COLLECTION','members','ARRAY',null,['rows'])],
    group:[input('rows','COLLECTION','members','OBJECT[]')]
  };
  return {status:'PARTIAL',diagnostics:[],nodes:graph.nodes.map(node=>({...node,validationAttempt:'check',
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
    if(path.endsWith('/graph-directory'))return send({items:[{graphId,title,revision:state.revision,analysisState:'PARTIAL'}],nextAfter:null});
    if(path.endsWith('/graphs/pressure'))return send({graphId,title,revision:state.revision,
      graphJson:JSON.stringify(state.graph),editorStateJson:JSON.stringify(state.editor),analysis:analysis(state.graph)});
    if(path.endsWith('/plan-preview'))return send({graphId,revision:body.expectedRevision,saveId:body.saveId,
      inputFingerprint:items[0].packageDigest,analysis:analysis(JSON.parse(body.graphJson))});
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
async function open(page){
  await page.goto(origin);
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill('T'.repeat(40));
  await button(page,'连接工作台').click();
  await button(page,'规则编排').click();
  await page.locator('.rule-row').click();
  await expect(page.getByTestId('graph-node')).toHaveCount(4);
}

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
