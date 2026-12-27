import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';

let vite,origin;
test.beforeAll(async()=>{
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://127.0.0.1:'+vite.httpServer.address().port;
});
test.afterAll(async()=>vite?.close());

const sample=JSON.parse(readFileSync(new URL('../../../workbench-service/src/test/scenarios/scenario-planning/METER.json',import.meta.url)));
const {edit,scenario}=sample;
const graph=JSON.parse(edit.graphJson);
const catalog=Object.entries(sample.request.packages).map(([operatorType,pin],i)=>({
  ...pin,operatorType,operationId:'op'+i,packageId:operatorType,packageVersion:'1.0.0',state:'AVAILABLE'
}));
const panel=page=>page.getByRole('region',{name:'电量节点配置'});
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const range='METERING_SCOPE/meters/1',calendar='PRODUCTION_CALENDAR/line/1';
async function open(page,write){
  const state={reads:[],posts:[],fail:'',errors:[]};
  page.on('pageerror',error=>state.errors.push(error.message));
  const analysis={status:'PARTIAL',diagnostics:[],nodes:graph.nodes.map(n=>({...n,
    normalizedConfigJson:n.configJson,validationAttempt:'checked',ports:[]})),plan:null};
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://localhost:59999'}}));
  await page.route(origin+'/api/**',route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    if(request.method()==='POST')state.posts.push(path);
    if(path.endsWith('/operator-access'))return send({spaceId:'plant',actorId:'reader',graphWrite:write,manage:false,upload:false});
    if(path.endsWith('/catalog'))return send({items:catalog,nextAfter:null});
    if(path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
    if(path.endsWith('/graphs/graph'))return send({graphId:'graph',title:edit.title,revision:'1',
      graphJson:edit.graphJson,editorStateJson:edit.editorStateJson,analysis});
    if(write&&path.endsWith('/plan-preview')){
      const input=request.postDataJSON();
      const raw=['graph','1',input.title,input.graphJson,input.editorStateJson].map(s=>s.length+':'+s).join('');
      return send({graphId:'graph',revision:'1',saveId:input.saveId,
        inputFingerprint:'sha256:'+createHash('sha256').update(raw).digest('hex'),scenario,analysis});
    }
    const base='/api/control/spaces/plant/assets/metering/GROUP/U01/';
    if(path.startsWith(base)){
      const key=path.slice(base.length);
      state.reads.push(key);
      if(state.fail==='denied')return send({code:'ACCESS_DENIED'},403);
      const [kind,resourceId,version]=key.split('/');
      const ref={spaceId:'plant',kind,resourceId,version};
      const span={startMillis:'0',endMillis:'86400000'};
      if(key===range)return send({formatVersion:1,ref,...span,points:scenario.points.map(p=>({
        pointId:p.businessPointId,direction:'IMPORT',unit:'kWh',multiplierOwner:'SOURCE',
        multiplier:'1',objects:[p.member],exhaustive:true,includes:[]}))});
      if(key===calendar)return send({formatVersion:1,ref:state.fail==='wrong'?{...ref,version:'2'}:ref,
        zoneId:'UTC',cutover:'00:00',maintenance:[],days:[{date:'1970-01-01',replacement:false,
          shifts:[{code:'morning',name:'白班',kind:'SHIFT',...span}]}]});
    }
    return send({code:'FORBIDDEN'},403);
  });
  await page.goto(origin+'/?space=plant&view=graph&graph=graph&revision=1&node=shift');
  await page.locator('#credential').fill('X'.repeat(40));
  await button(page,'连接工作台').click();
  await expect(panel(page)).toContainText('表计主路径');
  return state;
}

test('只读打开原修订不沿用上次预检，不查资源或编辑参数',async({page})=>{
  const state=await open(page,false);
  await expect(panel(page)).toContainText('未取得匹配的本次预检');
  await expect(panel(page).locator('form')).toHaveCount(0);
  await expect(button(page,'运行此修订')).toHaveCount(0);
  expect(state).toMatchObject({reads:[],posts:[],errors:[]});
});

test('同一预检只读原机组精确版本，拒绝错版和撤权并清空已读日历',async({page})=>{
  const state=await open(page,true),detail=panel(page);
  const inspect=button(detail,'核对机组原版覆盖');
  await inspect.click();
  await expect(detail).toContainText('白班');
  await expect(detail).toContainText('P1.reading · P1 · 倍率 1');
  state.fail='wrong';
  await inspect.click();
  await expect(detail.getByRole('alert')).toContainText('返回版本与选择不符');
  await expect(detail).not.toContainText('白班');
  state.fail='denied';
  await inspect.click();
  await expect(detail.getByRole('alert')).toContainText('无权读取原版资源');
  await expect(detail.locator('form')).toHaveCount(0);
  await expect(detail).not.toContainText('P1.reading');
  await expect(detail).not.toContainText('继承日历');
  expect(state.reads).toEqual([range,calendar,range,calendar,range]);
  expect(state.posts).toEqual(['/api/workbench/spaces/plant/graphs/graph/plan-preview']);
  expect(state.errors).toEqual([]);
});
