import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {readFileSync} from 'node:fs';
import {button,capture,confirmBinding,definitions,fromDirectory,group} from '../acceptance/asset-flow.mjs';

const before = JSON.parse(readFileSync(new URL('../../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json',import.meta.url),'utf8'));
const {stream,ref} = before, spaceId = ref.spaceId;
const point = {...before.template,name:'驱动端温度',type:'FLOAT64'};
const template = {templateId:'pump',revision:'1',name:'循环泵',points:[point]};
const directory = 'ingress&source='+stream.ref.sourceInstanceId+'&stream=pump-temperature&streamRevision=1&parserRevision=3';
const graph = 'graph&graph=thermal&revision=7&node=input';
const credential = 'W'.repeat(40);
let vite,root;
test.beforeAll(async () => {
  vite = await createServer({server:{host:'127.0.0.1',port:0}});
  await vite.listen();
  root = 'http://127.0.0.1:'+vite.httpServer.address().port+'/';
});
test.afterAll(async () => vite?.close());

async function fixture(page,empty=false) {
  const data = {spaceId,writable:true,templates:[],assets:[],groups:[]};
  const state = {data,denied:false,stale:false,unknown:false,writes:[],plans:[],comparisons:0};
  const catalog = {stream,nextAfter:null,points:[1,2,3].flatMap(i => ['de','nde'].map(code => ({
    deviceId:'D'+i,fieldPath:'properties.'+code,acquisitionPointId:'cp'+i+code
  })))};
  if (!empty) {
    data.templates.push(template);
    for (const i of [1,2,3]) {
      const assetId = 'P10'+i;
      data.assets.push({assetId,name:'循环泵 '+i,templateId:'pump',revision:'1',
        points:[{...point,businessPointId:'bp10'+i+'de',binding:i===3?null:{...before.bindings[assetId],stream:stream.ref}}]});
    }
    data.groups.push({groupId:'G1',revision:'3',members:['P101','P102','P103'],snapshots:[ref]});
  }
  const digest = ref.contentDigest;
  const node = {operatorType:'gewu.point.input',packageDigest:digest,nodeId:'input',catalogGeneration:'1',
    configJson:JSON.stringify({...stream.ref,snapshot:ref,templatePointId:point.templatePointId})};
  const analysis = {status:'INVALID',diagnostics:[{code:'BINDING_MISSING',nodeId:'input',severity:'ERROR'}]};
  await page.route('**/workbench-runtime.json', r => r.fulfill({json:{pluginOrigin:'http://localhost:49999'}}));
  await page.route(root+'api/**', async route => {
    const req = route.request(), url = new URL(req.url()), path = url.pathname;
    const send = (json,status=200) => route.fulfill({json,status});
    expect(req.headers().authorization).toBe('Bearer '+credential);
    if (path.endsWith('/operator-access')) return send({spaceId,actorId:'operator',graphWrite:true,manage:false,upload:false});
    if (path.endsWith('/acquisition/catalog')) return send(catalog);
    if (path.endsWith('/catalog') || path.endsWith('/graph-directory')) return send({items:[],nextAfter:null});
    if (path.endsWith('/graphs/other')) return send({graphId:'other',revision:'8',title:'另一份草稿',
      graphJson:JSON.stringify({nodes:[],edges:[]}),editorStateJson:'{}',analysis:{status:'PARTIAL',diagnostics:[]}});
    if (path.endsWith('/graphs/thermal')) return send({graphId:'thermal',revision:'7',title:'温度',
      graphJson:JSON.stringify({nodes:[node],edges:[]}),editorStateJson:'{}',analysis});
    if (path.endsWith('/plan-preview')) {
      const body = req.postDataJSON();
      state.plans.push(body);
      return send({graphId:'thermal',revision:'7',saveId:body.saveId,inputFingerprint:digest,analysis});
    }
    const base = '/api/control/spaces/plant-a/assets';
    if (!path.startsWith(base)) return send({code:'NOT_FOUND'},404);
    if (state.denied) return send({code:'FORBIDDEN'},403);
    if (path === base) return send(data);
    const group = data.groups[0];
    if (path === base+'/groups/G1/comparison') {
      state.comparisons++;
      expect(url.searchParams.get('contentDigest')).toBe(ref.contentDigest);
      expect(url.searchParams.get('groupRevision')).toBe(group.revision);
      const missing = data.assets[2].points[0].binding ? [] : ['P103'];
      return send({before,groupRevision:state.stale?'0':group.revision,members:group.members,
        added:['P103'],removed:[],missing,bindingChanges:['P103']});
    }
    const body = req.postDataJSON();
    const {id,expectedRevision,name,points,members} = body;
    state.writes.push(body);
    if (state.unknown) return send({code:'RESULT_UNKNOWN'},503);
    if (state.stale) return send({code:'ASSET_REVISION_CONFLICT'},409);
    const revision = String(BigInt(expectedRevision)+1n);
    const asset = data.assets.find(a => a.assetId===id);
    switch (path.slice(base.length)) {
      case '/templates': data.templates.push({templateId:id,name,revision,points}); break;
      case '/assets': data.assets.push({assetId:id,name,revision,templateId:body.templateId,
        points:points.map(p => ({...point,...p,binding:null}))}); break;
      case '/extensions': asset.points.push(body.point); asset.revision=revision; break;
      case '/groups': data.groups=[{groupId:id,revision,members,snapshots:group?.snapshots??[]}]; break;
      case '/snapshots': group.snapshots.push(ref); group.revision=revision; break;
      case '/bindings': {
        if (state.pause) await state.pause;
        expect(asset.revision).toBe(expectedRevision);
        const p = asset.points.find(p=>p.businessPointId===body.businessPointId);
        p.binding = {...body,bindingRevision:'1'};
        asset.revision=revision;
        if (group) group.revision=String(Number(group.revision)+1);
        break;
      }
      default:return send({code:'NOT_FOUND'},404);
    }
    return send({spaceId,id,revision});
  });
  return state;
}

async function connect(page,target) {
  await page.goto(root+'?space=plant-a&view='+target);
  await page.locator('#credential').fill(credential);
  await button(page,'连接工作台').click();
}

test('百泵初始清单按资产返回，缺出口和直报使用各自的模板',async({page})=>{
  const state=await fixture(page,true);
  const csv=readFileSync(new URL('../../../build-support/local-integration/pump-samples/v1/pumps.csv',import.meta.url),'utf8');
  const pressure={...stream.ref,sourceInstanceId:'pressure-input',streamId:'pressures'};
  const spec=(pointCode,name)=>({pointCode,name,type:'FLOAT64',unit:'MPa',templatePointId:'pump.'+pointCode});
  const pair={templateId:'pair',revision:'1',name:'进出口测量',points:[spec('inlet','入口压力'),spec('outlet','出口压力')]};
  const direct={templateId:'direct',revision:'1',name:'直报压差',points:[spec('delta','直报压差')]};
  state.data.templates=[pair,direct];
  state.data.writable=false;
  // 压差场景单独装入授权目录，不把均温机组的成员和快照带入百泵样本。
  state.data.assets=csv.trim().split(/\r?\n/).slice(1).map(line=>{
    const [assetId,,inlet,outlet,delta]=line.split(',');
    const template=delta?direct:pair;
    return {assetId,templateId:template.templateId,name:'循环泵 '+assetId,revision:'1',
      points:template.points.map(p=>{
        const id={inlet,outlet,delta}[p.pointCode];
        return {...p,businessPointId:assetId+'.'+p.pointCode,binding:id?{acquisitionPointId:id,
          deviceId:id.split('.')[0],fieldPath:'properties.'+p.pointCode,stream:pressure,bindingRevision:'1'}:null};
      })};
  });
  expect(state.data.assets).toHaveLength(100);
  await connect(page,'assets');
  const search=page.getByLabel('筛选实例'),detail=page.locator('.asset-panel .detail');
  await search.fill('P06');
  await page.locator('.object-choice').filter({hasText:'P061'}).click();
  await expect(detail).toContainText('D061.inlet');
  await expect(detail.locator('.asset-line').last()).toContainText('未绑定');
  await button(page,'首页').click();
  await page.goBack();
  await expect(search).toHaveValue('P06');
  await expect(detail).toContainText('实例 P061');
  if(process.env.REVIEW_EVIDENCE)await page.screenshot({path:process.env.REVIEW_EVIDENCE+'/pressure.png'});
  await page.locator('.object-choice').filter({hasText:'P062'}).click();
  await expect(detail.locator('.asset-line')).toHaveCount(1);
  await expect(detail).toContainText('D062.delta');
  expect(state.writes).toHaveLength(0);
});

test('资产筛选按历史页恢复，切换分类后不保留上个对象',async ({page}) => {
  const state=await fixture(page);
  await connect(page,'assets');
  const search=page.getByLabel('筛选实例');
  await search.fill('P101');
  await page.locator('.object-choice').click();
  await button(page,'首页').click();
  await button(page,'业务资产').click();
  await expect(search).toHaveValue('P101');
  await search.fill('P103');
  await page.locator('.object-choice').click();
  await button(page,'机组').click();
  await expect(page).not.toHaveURL(/asset=P103/);
  await page.getByLabel('筛选机组').fill('G1');
  await page.goBack();
  await page.goBack();
  await expect(search).toHaveValue('P101');
  await expect(page.locator('.asset-panel .detail')).toContainText('实例 P101');
  await page.goForward();
  await page.goForward();
  await expect(page.getByLabel('筛选机组')).toHaveValue('G1');
  expect(page.url()).not.toContain('G1');
  expect(state.writes).toHaveLength(0);
});

test('模板继承、受控扩展、两泵绑定、冻结、增加成员与重查原修订',async ({page}) => {
  const state = await fixture(page,true);
  await connect(page,'assets');
  await definitions(page);
  expect(state.data.templates[0].points).toEqual([point]);
  expect(state.data.assets.map(a=>a.points.length)).toEqual([1,1,2]);
  await connect(page,directory);
  await fromDirectory(page,1);
  await fromDirectory(page,2);
  await connect(page,'assets');
  await group(page);
  expect(state.comparisons).toBe(2);
  expect(state.data.assets.map(a=>a.points[0].binding.acquisitionPointId)).toEqual(['cp1de','cp2de','cp3de']);
});

for (const [width,height] of [[1920,1080],[1440,900],[1366,768],[1038,617],[390,844]]) {
  test('目录预选、确认、返回与缺绑定位 '+width+'×'+height,async ({page}) => {
    await page.setViewportSize({width,height});
    const state = await fixture(page);
    state.data.assets[0].points[0].binding=null;
    await connect(page,directory);
    await fromDirectory(page,1,width);
    expect(state.writes).toEqual([{id:'P101',expectedRevision:'1',businessPointId:'bp101de',stream:stream.ref,
      deviceId:'D1',fieldPath:'properties.de',acquisitionPointId:'cp1de'}]);
    await connect(page,'assets');
    await button(page,'机组').click();
    await page.getByRole('button',{name:/G1/}).click();
    await page.getByLabel('对比历史快照').selectOption('1');
    await expect(page.locator('.history')).toContainText('新增 P103');
    await capture(page,'compare-'+width);
  });
}

test('同型异义、过时差异与撤权不展示原清单',async ({page}) => {
  const state = await fixture(page);
  await connect(page,directory.replace('ingress','assets')+'&point=cp1nde');
  await page.getByRole('button',{name:/P101/}).click();
  await expect(page.locator('.detail')).toContainText('用途不符');
  await expect(button(page,'换绑')).toHaveCount(0);
  await connect(page,'assets');
  await button(page,'机组').click();
  await page.getByRole('button',{name:/G1/}).click();
  state.stale=true;
  await page.getByLabel('对比历史快照').selectOption('1');
  await expect(page.getByRole('alert')).toContainText('无法核对');
  await expect(page.locator('.history')).toHaveCount(0);
  state.denied=true;
  await button(page,'刷新资产').click();
  await expect(page.getByRole('alert')).toContainText('无权');
  await expect(page.getByText(/P101/)).toHaveCount(0);
  expect(state.writes).toHaveLength(0);
});
for (const failure of ['unknown','stale']) test('写入未确认时清空待写基准且不自动重试 '+failure,async ({page}) => {
  const state = await fixture(page);
  state[failure]=true;
  await connect(page,directory.replace('ingress','assets')+'&point=cp3de');
  await page.getByRole('button',{name:/P103/}).click();
  await button(page,'绑定').click();
  await page.getByRole('checkbox').check();
  await button(page,'确认绑定').click();
  await expect(page.getByRole('alert')).toContainText(failure==='unknown'?'待核实':'已过时');
  await button(page,'刷新资产').click();
  await expect(page.locator('.detail')).toContainText('未绑定');
  expect(state.writes).toHaveLength(1);
});

test('输入节点取消保留阻断，补绑重查全员和原稿计划，不改写 R1',async ({page}) => {
  const state = await fixture(page);
  await connect(page,graph);
  await button(page,'核对成员与补绑').click();
  await expect(button(page,'补绑 P103')).toBeVisible();
  await capture(page,'input-missing');
  await button(page,'取消并返回输入节点').click();
  expect(state.plans).toHaveLength(0);
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','input');
  await expect(page.getByRole('link',{name:'查看 1 条提示'})).toBeVisible();
  await button(page,'核对成员与补绑').click();
  await button(page,'补绑 P103').click();
  await page.getByRole('button',{name:/cp3de/}).click();
  await confirmBinding(page,3);
  await expect(button(page,'返回并重查计划')).toBeEnabled();
  await capture(page,'input-repaired');
  await button(page,'返回并重查计划').click();
  await expect.poll(()=>state.plans.length).toBe(1);
  expect(state.comparisons).toBe(3);
  expect(JSON.parse(JSON.parse(state.plans[0].graphJson).nodes[0].configJson).snapshot).toEqual(ref);
  await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','input');
  await expect(page.getByRole('link',{name:'查看 1 条提示'})).toBeVisible();
  await capture(page,'input-return');
});

test('补绑提交未返回时切换规则，迟到的回执不能更新新草稿',async ({page}) => {
  const state = await fixture(page);
  const pending = Promise.withResolvers();
  state.pause = pending.promise;
  await connect(page,graph);
  await button(page,'核对成员与补绑').click();
  await button(page,'补绑 P103').click();
  await page.getByRole('button',{name:/cp3de/}).click();
  await page.getByRole('checkbox').check();
  await button(page,'确认绑定').click();
  await expect.poll(()=>state.writes.length).toBe(1);
  await page.goBack();
  await button(page,'切换 / 新建').click();
  await page.getByLabel('规则 ID',{exact:true}).fill('other');
  await button(page,'打开规则').click();
  await expect(page).toHaveURL(/graph=other&revision=8/);
  const receipt = page.waitForResponse(r=>r.url().endsWith('/assets/bindings'));
  pending.resolve();
  await receipt;
  await expect(page).toHaveURL(/graph=other&revision=8/);
  expect(state.plans).toEqual([]);
  expect(state.comparisons).toBe(1);
});
