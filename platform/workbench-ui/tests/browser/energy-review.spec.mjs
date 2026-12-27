import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {readFileSync} from 'node:fs';

let server,url;
test.beforeAll(async()=>{
  server=await createServer({server:{host:'127.0.0.1',port:0}});
  await server.listen();
  url='http://127.0.0.1:'+server.httpServer.address().port+'/';
});
test.afterAll(async()=>server?.close());
const button=(p,name)=>p.getByRole('button',{name,exact:true});
const fixture=name=>JSON.parse(readFileSync(new URL('../../../contract-json/src/test/resources/metering-calendar/v1/'+name+'.json',import.meta.url)));
const dialog=page=>page.getByRole('dialog',{name:'电量核对'});
const capture=async(panel,info,name)=>{
  await panel.screenshot({path:info.outputPath(name+'.png')});
  expect(await panel.evaluate(el=>el.scrollWidth<=el.clientWidth+1)).toBe(true);
};

async function open(page,revision='8'){
  const token='F'.repeat(40);
  const state={writes:[],reads:[],errors:[],fail:''};
  page.on('pageerror',e=>state.errors.push(e.message));
  const node={nodeId:'shift',operatorType:'区间汇总',packageDigest:'sha256:'+'1'.repeat(64),catalogGeneration:'1',configJson:'{}'};
  const graph={graphId:'energy',revision:'8',title:'车间电量',editorStateJson:'{}',graphJson:JSON.stringify({nodes:[node],edges:[]}),
    analysis:{status:'PARTIAL',diagnostics:[],nodes:[{...node,validationAttempt:'checked',normalizedConfigJson:'{}',ports:[]}]}};
  const samples=[fixture('calendar-v3'),fixture('calendar-v4'),fixture('scope')];
  const path='/api/control/spaces/plant/assets/metering/ASSET/A';
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://localhost:59999'}}));
  await page.route(url+'api/**',route=>{
    const req=route.request(),p=new URL(req.url()).pathname;
    expect(req.headers().authorization).toBe('Bearer '+token);
    if(req.method()!=='GET')state.writes.push(p);
    const send=(json,status=200)=>route.fulfill({json,status});
    if(p.endsWith('/operator-access'))return send({actorId:'operator',spaceId:'plant',graphWrite:false,manage:false,upload:false});
    if(p.endsWith('/catalog'))return send({items:[],nextAfter:null});
    if(p.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
    if(p.endsWith('/graphs/energy'))return send(graph);
    if(p.endsWith('/assets'))return send({spaceId:'plant',writable:false,groups:[],
      templates:[{templateId:'meter',revision:'1',name:'表计',points:[]}],
      assets:[{assetId:'A',name:'设备A',revision:'1',templateId:'meter',points:[]}]});
    if(p===path)return send({spaceId:'plant',target:{kind:'ASSET',id:'A'},directoryRevision:'7',canPublish:false,canSetDefault:false,
      calendar:{spaceId:'plant',resourceId:'line',publishedVersion:'3',origin:'ASSET_INHERITED'},sourceLabel:'一线',localDefault:null,
      resources:samples.map(({ref})=>({ref,name:ref.resourceId,status:'EXPIRED',affected:[]}))});
    if(p.startsWith(path+'/')){
      state.reads.push(p);
      if(state.fail==='denied')return send({code:'ACCESS_DENIED'},403);
      if(state.fail==='missing')return send({code:'CALENDAR_VERSION_MISSING'},404);
      if(state.fail==='wrong')return send(samples[1]);
      return send(samples.find(({ref})=>p.endsWith('/'+[ref.kind,ref.resourceId,ref.version].join('/'))));
    }
    return send({code:'NOT_FOUND'},404);
  });
  await page.goto(url+'?space=plant&view=graph&graph=energy&revision='+revision+'&node=shift');
  await page.locator('#credential').fill(token);
  await button(page,'连接工作台').click();
  if(revision==='8'){
    await expect(page.locator('.graph-node-selected')).toHaveCount(1);
    await button(page,'电量核对').click();
    await expect(dialog(page)).toContainText('修订 8 · shift');
  }
  return state;
}

test('只读画布共用一笔跨期依据、迟到与缺终值，返回原修订和节点',async({page,browser},info)=>{
  console.log('Chrome',browser.version());
  await page.setViewportSize({width:1366,height:1000});
  const state=await open(page),panel=dialog(page);
  const result=panel.getByRole('status');
  await expect(result).toHaveText('班次已确认 240 + 未分配 20 = 直接日报 260 kWh');
  await expect(panel.getByText('97.92%')).toHaveCount(2);
  for(const shift of ['一班','二班']){
    await button(panel,shift+'缺口').click();
    await expect(panel.getByRole('region')).toContainText('M01-470-490');
    await expect(panel.getByRole('region')).toContainText('两班只引用同一笔');
  }
  await capture(panel,info,'unallocated');
  await panel.getByLabel('交班依据').selectOption('late');
  await button(panel,'一班缺口').click();
  await expect(result).toHaveText('班次已确认 254 + 截止后确认 6 = 直接日报 260 kWh');
  await expect(panel.getByRole('region')).toContainText('原定稿 80 保持不变');
  await capture(panel,info,'late');
  await panel.getByLabel('一班截止').selectOption('15');
  await expect(panel.locator('tbody tr td:first-of-type')).toHaveText(['86','114','60','260']);
  await panel.getByLabel('交班依据').selectOption('replacement');
  await button(panel,'二班缺口').click();
  await expect(panel.getByRole('region')).toContainText('20 分钟用量未知');
  await expect(panel.locator('tbody tr:last-child')).toContainText('1420 / 1440');
  await expect(result).toContainText('完整量不可用');
  await capture(panel,info,'replacement');
  await button(panel,'返回画布').click();
  await expect(dialog(page)).toHaveCount(0);
  await expect(page.locator('.graph-node-selected')).toHaveCount(1);
  expect(page.url()).toContain('graph=energy&revision=8&node=shift');
  expect(state.writes).toEqual([]);
  expect(state.errors).toEqual([]);
});

test('重复总分表拦截，选择积分不累计，窄屏验证',async({page},info)=>{
  const state=await open(page),panel=dialog(page);
  for(const id of ['M11','M12'])await panel.getByLabel(id+' ·').check();
  await expect(panel.getByRole('alert')).toContainText('260 + 160 + 90 = 510');
  await expect(panel.getByRole('table')).toHaveCount(0);
  await capture(panel,info,'blocked');
  await panel.getByLabel('M01 ·').uncheck();
  await expect(panel).toContainText('已计量 250 kWh');
  await panel.getByLabel('主路径').selectOption('power');
  await expect(panel.getByRole('status')).toContainText('积分已确认 27.5 kWh');
  await panel.getByLabel('功率前值有效期').selectOption('10');
  await expect(panel.getByRole('status')).toContainText('积分已确认 25 kWh · 完整量 不可用');
  await page.setViewportSize({width:390,height:844});
  await capture(panel,info,'mobile');
  await panel.getByLabel('主路径').selectOption('meter');
  await panel.getByRole('combobox',{name:'周期',exact:true}).selectOption('pump');
  await expect(panel.getByRole('status')).toContainText('表计已确认 27.5 kWh');
  await page.keyboard.press('Escape');
  await expect(dialog(page)).toHaveCount(0);
  expect(state.errors).toEqual([]);
});

test('旧画布修订禁止借当前版本核对',async({page})=>{
  await open(page,'7');
  await expect(page.getByText(/链接中的修订或节点已失效/)).toBeVisible();
  await expect(button(page,'电量核对')).toBeDisabled();
});

test('只读精确回读，错版、缺版及撤权不得留下旧依据或回退样本',async({page})=>{
  const state=await open(page),panel=dialog(page);
  await button(panel,'已发布资源').click();
  await panel.getByLabel('资产位置').selectOption('0');
  const preview=button(panel,'预览所选版本');
  await preview.click();
  await expect(panel).toContainText('夜班 · 720 分钟');
  await panel.getByLabel('周期视图').selectOption('NATURAL_DAY');
  await expect(panel.getByRole('alert')).toContainText('日历未覆盖');
  for(const [fail,reason] of [['wrong','返回版本与选择不符'],['missing','原日历版本不存在'],['denied','没有计量资源查看权限']]){
    state.fail=fail;
    await preview.click();
    await expect(panel.getByRole('alert')).toContainText(reason);
    await expect(panel).not.toContainText('夜班');
    await expect(panel).not.toContainText('直接日报');
  }
  await expect(panel.getByLabel('日历版本')).toHaveCount(0);
  await expect(panel).not.toContainText('设备A');
  expect(state.reads.map(p=>p.split('/').at(-1))).toEqual(['3','1','3','3','3']);
  expect(state.writes).toEqual([]);
  expect(state.errors).toEqual([]);
});
