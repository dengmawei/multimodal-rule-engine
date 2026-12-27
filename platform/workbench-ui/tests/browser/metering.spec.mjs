import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {readFileSync} from 'node:fs';

const sample=name=>JSON.parse(readFileSync(new URL('../../../contract-json/src/test/resources/metering-calendar/v1/'+name+'.json',import.meta.url),'utf8'));
let server,url;
test.beforeAll(async()=>{
  server=await createServer({server:{host:'127.0.0.1',port:0}});
  await server.listen();
  url='http://127.0.0.1:'+server.httpServer.address().port+'/';
});
test.afterAll(async()=>server?.close());
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const calendar='PRODUCTION_CALENDAR/line/',scope='METERING_SCOPE/workshop/';
const field=(page,path)=>page.locator('[data-path="'+path+'"]');
const choose=(page,key)=>page.getByLabel('已发布版本').selectOption(key);
const dialog=page=>page.locator('dialog[open]');
const screenshot=async(page,info,name)=>{
  await dialog(page).screenshot({path:info.outputPath(name+'.png')});
  expect(await dialog(page).evaluate(el=>el.scrollWidth<=el.clientWidth+1)).toBe(true);
};

async function open(page,options={}){
  const inherited=sample('inherited');
  const template={templatePointId:'power',pointCode:'power',type:'FLOAT64',name:'电量',unit:'kWh'};
  const data={spaceId:'plant',writable:!options.readOnly,groups:[],templates:[{templateId:'meter',revision:'1',name:'表计',points:[template]}],
    assets:['A','B','C'].map((assetId,i)=>({assetId,name:'生产线 '+assetId,revision:'1',templateId:'meter',
      points:[{...template,businessPointId:'M1'+(i+1),binding:null}]}))};
  const base='/api/control/spaces/plant/assets',path=base+'/metering/ASSET/A';
  const credential='W'.repeat(40);
  const state={writes:[],reads:[],bodies:new Map(),denied:false};
  const index={spaceId:'plant',target:{kind:'ASSET',id:'A'},directoryRevision:'7',
    canPublish:true,canSetDefault:true,sourceLabel:inherited.sourceId,localDefault:null,resources:[],
    calendar:{spaceId:'plant',resourceId:'line',publishedVersion:'3',origin:inherited.source}};
  function publish(body,name){
    const {ref}=body;
    state.bodies.set(path+'/'+[ref.kind,ref.resourceId,ref.version].join('/'),body);
    index.resources.push({name,ref,status:'EXPIRING',affected:[{graphId:'energy',graphRevision:'8',nodeId:'shift'}]});
  }
  publish(sample('calendar-v3'),'一线班表');
  publish(sample('calendar-v4'),'一线调班');
  publish(sample('scope'),'车间用电');
  if(options.empty){
    index.resources=[];
    index.calendar=index.sourceLabel=null;
    state.bodies.clear();
  }
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://localhost:49999'}}));
  await page.route(url+'api/**',route=>{
    const req=route.request(),p=new URL(req.url()).pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    expect(req.headers().authorization).toBe('Bearer '+credential);
    if(p.endsWith('/operator-access'))return send({spaceId:'plant',actorId:'operator',graphWrite:true,manage:false,upload:false});
    if(p===base)return send(data);
    if(!p.startsWith(path))return send({code:'NOT_FOUND'},404);
    if(state.denied)return send({code:'ACCESS_DENIED'},403);
    if(req.method()==='GET'){
      state.reads.push(p);
      if(options.error)return send({code:options.error},409);
      if(p===path)return send(index);
      if(state.missing)return send({code:'CALENDAR_VERSION_MISSING'},404);
      if(state.wrong)return send(sample('calendar-v3'));
      return send(state.bodies.get(p));
    }
    const body=req.postDataJSON();
    state.writes.push(body);
    if(options.reject)return send({code:'ACCESS_DENIED'},403);
    if(options.stale)return send({code:'ASSET_REVISION_CONFLICT'},409);
    if(p===path+'/publish')publish(body.resource,body.name);
    else if(p===path+'/default'){
      expect(body.expectedRevision).toBe(index.directoryRevision);
      index.localDefault=body.calendar?{...inherited.ref,version:body.calendar.publishedVersion}:null;
      index.sourceLabel=body.calendar?'A':inherited.sourceId;
      index.calendar=body.calendar??{...index.calendar,publishedVersion:'3'};
    }else return send({code:'NOT_FOUND'},404);
    index.directoryRevision=String(Number(index.directoryRevision)+1);
    return options.unknown?send({code:'RESULT_UNKNOWN'},503):send({directoryRevision:index.directoryRevision});
  });
  await page.goto(url+'?space=plant&view=assets&asset=A');
  await page.locator('#credential').fill(credential);
  await button(page,'连接工作台').click();
  await button(page,'日历与计量关系').click();
  if(!options.error&&!options.empty)await expect(dialog(page)).toContainText('夜班 · 12 小时');
  return state;
}

test.describe('计量资源固定响应',()=>{
  test('跨午夜、调班差异、共同边界、默认保存和旧版精确回读',async({page,browser},info)=>{
    console.log('Chrome',browser.version());
    await page.setViewportSize({width:1366,height:1190});
    const state=await open(page);
    await expect(dialog(page)).toContainText('资产继承 · lineA');
    await expect(dialog(page)).toContainText('检修　2026-01-17 11:00 至 2026-01-17 12:00');
    await choose(page,calendar+'4');
    await expect(dialog(page)).toContainText('次日 08:00');
    for(const text of ['白班 · 13 小时','夜班 · 11 小时','未排班 · 12 小时','2 个生产日变化','energy R8','自然日 · 冲突','班次 · 共同边界'])
      await expect(dialog(page)).toContainText(text);
    await screenshot(page,info,'calendar');
    await page.getByLabel('预演交接时刻').fill('2026-01-18T19:00');
    await expect(dialog(page)).toContainText('生产日 · 冲突');
    await button(page,'保存为本级默认').click();
    await button(page,'确认变更').click();
    await expect(dialog(page)).toContainText('默认日历变更已回读');
    expect(state.writes).toEqual([{expectedRevision:'7',calendar:{spaceId:'plant',resourceId:'line',publishedVersion:'4',origin:'ASSET_INHERITED'}}]);
    await button(page,'撤销本级默认').click();
    await button(page,'确认变更').click();
    await expect(dialog(page)).toContainText('资产继承 · lineA');
    await choose(page,calendar+'3');
    await expect(dialog(page)).toContainText('夜班 · 12 小时');
    expect(state.reads.at(-1)).toMatch(/line\/3$/);
    await button(page,'返回资产').click();
    await expect(page).toHaveURL(/asset=A/);
  });

  test('缺班、重叠定位到对应输入，修复后发布新日历',async({page})=>{
    const state=await open(page);
    await choose(page,calendar+'4');
    await button(page,'编辑新版').click();
    await page.getByLabel('定位日期').selectOption('1');
    const input=field(page,'/days/1/shifts/1/startMillis');
    await input.fill('2026-01-18T22:00');
    await expect(dialog(page).getByRole('alert')).toContainText('缺班');
    await expect(button(page,'发布新版')).toBeDisabled();
    await dialog(page).getByRole('alert').click();
    await expect(input).toBeFocused();
    await input.fill('2026-01-18T20:00');
    await expect(dialog(page).getByRole('alert')).toContainText('重叠');
    await field(page,'/days/1/shifts/0/endMillis').fill('2026-01-18T20:00');
    await button(page,'发布新版').click();
    await button(page,'确认发布').click();
    await expect(dialog(page)).toContainText('新版已发布并回读');
    expect(state.writes[0].resource.ref.version).toBe('5');
    expect(state.writes[0].resource.days[1].shifts[0].endMillis).toBe('1768737600000');
    expect(state.writes[0].resource).not.toHaveProperty('sourceId');
    await choose(page,calendar+'4');
    await expect(dialog(page)).toContainText('夜班 · 11 小时');
  });

  test('总分表覆盖、精确倍率发布、结果未知查证和缺绑定位',async({page},info)=>{
    await page.setViewportSize({width:1366,height:1190});
    const state=await open(page,{unknown:true});
    await choose(page,scope+'1');
    const checkbox=name=>dialog(page).getByRole('checkbox',{name,exact:true});
    for(const id of ['A','B','M11','M12'])await checkbox(id).check();
    await expect(dialog(page)).toContainText('范围可加');
    await checkbox('M01').check();
    await expect(dialog(page)).toContainText('总表与所含分表不能相加');
    await screenshot(page,info,'scope');
    await button(page,'编辑新版').click();
    await field(page,'/points/0/multiplier').fill('0');
    await expect(dialog(page)).toContainText('正数倍率');
    await field(page,'/points/0/multiplier').fill('9007199254740993.125');
    await button(page,'发布新版').click();
    await button(page,'确认发布').click();
    await expect(dialog(page)).toContainText('结果待核实');
    await expect(button(page,'发布新版')).toBeDisabled();
    await button(page,'查证原版本 workshop V2').click();
    await expect(dialog(page)).toContainText('新版已发布并回读');
    expect(state.writes).toHaveLength(1);
    expect(state.writes[0].resource.points[0].multiplier).toBe('9007199254740993.125');
    await button(page,'定位缺绑 M12').click();
    await expect(page).toHaveURL(/asset=B/);
    await expect(page.getByText(/M12 未绑定/)).toBeVisible();
  });

  test('空目录创建独立日历和计量范围，先显式声明实际归属',async({page})=>{
    const state=await open(page,{empty:true});
    await button(page,'新建日历').click();
    await field(page,'/ref/resourceId').fill('workdays');
    await field(page,'/name').fill('一线班次');
    await button(page,'追加生产日').click();
    await button(page,'拆班').click();
    await field(page,'/days/1/shifts/1/code').fill('night');
    await field(page,'/days/1/shifts/1/name').fill('夜班');
    await button(page,'发布新版').click();
    await button(page,'确认发布').click();
    await expect(dialog(page)).toContainText('新版已发布并回读');
    expect(state.writes[0].resource.days[0].shifts[0].kind).toBe('UNSCHEDULED');
    expect(state.writes[0].resource.days[1].shifts[1].kind).toBe('SHIFT');
    await button(page,'新建计量范围').click();
    await field(page,'/ref/resourceId').fill('meters');
    await field(page,'/name').fill('一线计量');
    await field(page,'/points/0/pointId').fill('M11');
    await field(page,'/points/0/unit').fill('kWh');
    await field(page,'/points/0/objects').fill('A');
    await page.getByRole('checkbox',{name:'穷尽覆盖'}).check();
    await button(page,'发布新版').click();
    await button(page,'确认发布').click();
    await expect(dialog(page)).toContainText('新版已发布并回读');
    expect(state.writes[1].resource.points[0].objects).toEqual(['A']);
  });

  test('窄屏只读、返回错版、缺版不回退、撤权清空定位',async({page},info)=>{
    await page.setViewportSize({width:390,height:844});
    const state=await open(page,{readOnly:true});
    await expect(button(page,'编辑新版')).toHaveCount(0);
    await screenshot(page,info,'mobile');
    state.wrong=true;
    await choose(page,calendar+'4');
    await expect(dialog(page)).toContainText('返回版本与选择不符');
    state.wrong=false;
    state.missing=true;
    await choose(page,calendar+'3');
    await expect(dialog(page)).toContainText('/calendar/publishedVersion');
    await expect(dialog(page)).not.toContainText('夜班');
    state.denied=true;
    await choose(page,calendar+'4');
    await expect(page.getByText(/无权操作业务资产/)).toBeVisible();
    await expect(page).not.toHaveURL(/asset=A/);
    await expect(page.getByText(/lineA/)).toHaveCount(0);
    expect(state.writes).toHaveLength(0);
  });

  test('同层继承冲突不给猜测默认值',async({page})=>{
    await open(page,{error:'CALENDAR_SOURCE_AMBIGUOUS'});
    await expect(dialog(page)).toContainText('同层有多个日历来源');
    await expect(button(page,'保存为本级默认')).toHaveCount(0);
  });

  test('目录修订冲突后重读原目录，不重发默认写入',async({page})=>{
    const state=await open(page,{stale:true});
    await button(page,'保存为本级默认').click();
    await button(page,'确认变更').click();
    await expect(dialog(page)).toContainText('目录修订已变化');
    await button(page,'重读资源').click();
    await expect(dialog(page)).toContainText('资产继承 · lineA');
    expect(state.writes).toHaveLength(1);
  });

  test('写后读回错误版本不能确认，原版本查证成功前不可再写',async({page})=>{
    const state=await open(page);
    await choose(page,calendar+'4');
    await button(page,'保存为本级默认').click();
    state.wrong=true;
    await button(page,'确认变更').click();
    await expect(dialog(page)).toContainText('结果待核实');
    await expect(dialog(page)).not.toContainText('默认日历变更已回读');
    await expect(button(page,'保存为本级默认')).toHaveCount(0);
    state.wrong=false;
    await button(page,'查证原版本 line V4').click();
    await expect(dialog(page)).toContainText('默认日历变更已回读');
    expect(state.writes).toHaveLength(1);
  });

  test('写时撤权撤下版本和旧来源',async({page})=>{
    await open(page,{reject:true});
    await button(page,'保存为本级默认').click();
    await button(page,'确认变更').click();
    await expect(page.getByText(/无权操作业务资产/)).toBeVisible();
    await expect(dialog(page)).toHaveCount(0);
    await expect(page).not.toHaveURL(/asset=A/);
  });
});
