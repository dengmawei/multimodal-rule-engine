import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {mkdir, readFile} from 'node:fs/promises';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {randomUUID} from 'node:crypto';

const fixture = name => readFile('../contract-json/src/test/resources/source-catalog/v1/'+name,'utf8');
const pages = await Promise.all([1,2,3].map(async n => JSON.parse(await fixture('hybrid/page-'+n+'.json'))));
const csv = await fixture('local/catalog.csv');
const external = pages[0].source.sourceInstanceId;
const local = 'kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ';
const button = (page,name) => page.getByRole('button',{name,exact:true});
const label = (page,name) => page.getByLabel(name,{exact:true});
const panel = page => page.getByRole('region',{name:'目录同步与一级映射'});
let vite,root;

test.beforeAll(async () => {
  vite = await createServer({server:{host:'127.0.0.1',port:0}});
  await vite.listen();
  root = 'http://127.0.0.1:'+vite.httpServer.address().port+'/';
});
test.afterAll(async () => vite?.close());

async function setup(page) {
  const state = {mode:'complete', requests:[], writes:[], directories:new Map(), unknown:false};
  await page.route('**/workbench-runtime.json',route => route.fulfill({json:{pluginOrigin:'http://localhost:4567'}}));
  await page.route(root+'api/**',route => {
    const url = new URL(route.request().url());
    const send = (json,status=200) => route.fulfill({json,status});
    switch (url.pathname.split('/').pop()) {
      case 'operator-access': return send({spaceId:'plant-a',actorId:'operator',manage:false,upload:false,graphWrite:false});
      case 'topics': return send({topics:['gateway','plantA']});
      case 'source': {
        const topic = url.searchParams.get('topic');
        const sourceInstanceId = topic==='plantA' ? local : external;
        return send({topic,clusterId:topic,sourceInstanceId,topicId:sourceInstanceId.split('.')[2],partitions:[0]});
      }
      case 'catalog': return state.directories.has(url.searchParams.get('parserRevision'))
        ? send(state.directories.get(url.searchParams.get('parserRevision'))) : send({code:'STREAM_NOT_FOUND'},404);
      case 'registrations': {
        const {stream,devices} = route.request().postDataJSON();
        state.writes.push({stream,devices});
        const points = devices.flatMap(({deviceId,points}) => points.map(p => ({deviceId,...p})));
        state.directories.set(stream.ref.parserRevision,{stream,points,nextAfter:null});
        return state.unknown ? send({code:'RESULT_UNKNOWN'},503) : send({stream,devices});
      }
      default: return send({items:[],nextAfter:null});
    }
  });
  await page.route(root+'v1/**',async route => {
    const url = new URL(route.request().url());
    expect(url.pathname).toBe('/v1/spaces/plant-a/sources/'+external+'/catalog');
    state.requests.push(url.search);
    const index = Number(url.searchParams.get('pageNumber'))-1;
    if (state.peer) {
      // 测试宿主代换凭据，只转发路径和查询参数，工作台令牌不出站。
      const response = await fetch(state.peer+url.pathname+url.search,{headers:{Authorization:'Bearer '+state.token}});
      return route.fulfill({status:response.status,json:await response.json()});
    }
    if (state.mode==='deny') return route.fulfill({status:403,json:{code:'FORBIDDEN'}});
    const json = structuredClone(pages[state.mode==='gap' && index===1 ? 2 : index]);
    if (state.mode==='stale') json.snapshotVersion = '6';
    if (state.mode==='conflict') json.items[0].pointName = '改名';
    return route.fulfill({json});
  });
  await page.goto(root+'?space=plant-a&view=ingress');
  await page.locator('#credential').fill('U'.repeat(40));
  await button(page,'连接工作台').click();
  await open(page,true);
  return state;
}

async function open(page,hybrid) {
  await button(page,'JSON 试解析').click();
  await button(page,hybrid?'混合来源':'独立来源').click();
  await button(page,'将字段和修订套用到当前 Kafka 来源').click();
  await button(page,'目录同步').click();
  await expect(button(page,'导入文件')).toBeEnabled();
}

async function fill(page,prefix,count) {
  await expect(panel(page)).toContainText('待映射 '+(2*count)+' 点');
  for (let n=1;n<=count;n++) for (const code of ['inlet','outlet']) {
    await label(page,'D00'+n+' '+code+' 采集点 ID').fill(prefix+n+'-'+code);
  }
  await button(page,'核对一级映射').click();
  await button(page,'确认登记').click();
}

async function capture(page,name) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(page.viewportSize().width);
  if (!process.env.CATALOG_EVIDENCE) return;
  await mkdir(process.env.CATALOG_EVIDENCE,{recursive:true});
  await page.screenshot({path:process.env.CATALOG_EVIDENCE+'/'+name+'.png',fullPage:page.viewportSize().width>600});
}

for (const width of [1440,390]) {
  test('同码不同源、断页保留、迟到拒绝、原批次查证和文件重跑 '+width,async ({page}) => {
    await page.setViewportSize({width,height:900});
    const state = await setup(page);
    const sync = () => button(page,'同步外部目录').click();
    state.unknown = true;
    await sync();
    await expect(panel(page)).toContainText('待映射 6 点');
    expect(state.requests).toEqual(['?pageNumber=1','?pageNumber=2&snapshotVersion=7','?pageNumber=3&snapshotVersion=7']);
    await capture(page,'mapping-'+width);
    await fill(page,'ext',3);
    await expect(button(page,'返回采样')).toBeDisabled();
    await button(page,'查证原批次').click();
    await expect(panel(page)).toContainText('本地已确认 6 点');
    for (const [mode,error] of [['gap','断页'],['stale','旧版迟到'],['conflict','同版内容冲突']]) {
      state.mode = mode;
      await sync();
      await expect(page.getByRole('alert')).toContainText(error);
      await expect(panel(page)).toContainText('ext3-outlet');
      await expect(button(page,'核对一级映射')).toHaveCount(0);
      if (mode==='gap') await capture(page,'gap-'+width);
    }
    state.mode = 'complete';
    await sync();
    await expect(panel(page)).toContainText('同版重读');
    await expect(panel(page)).toContainText('待映射 0 点');
    state.mode = 'deny';
    await sync();
    await expect(page.getByRole('alert')).toContainText('未授权');
    await expect(panel(page)).not.toContainText('ext3-outlet');
    await button(page,'返回采样').click();
    await label(page,'主题').selectOption('plantA');
    await expect(page.getByText(local,{exact:true})).toBeVisible();
    await open(page,false);
    const upload = () => label(page,'目录文件').setInputFiles({name:'catalog.csv',mimeType:'text/csv',buffer:Buffer.from(csv)});
    state.unknown = false;
    await upload();
    await fill(page,'plant',2);
    await expect(panel(page)).toContainText('本地已确认 4 点');
    await upload();
    await expect(panel(page)).toContainText('同版重读');
    await expect(panel(page)).toContainText('plant1-inlet');
    await expect(panel(page)).not.toContainText('ext1-inlet');
    expect(state.writes.map(r => r.stream.ref.sourceInstanceId)).toEqual([external,local]);
    await button(page,'查看采集目录').click();
    await expect(page.getByText('plant1-inlet',{exact:true})).toBeVisible();
  });
}

test('分页文件缺尾页、跨来源和缺字段拒绝，恢复后整批核对',async ({page}) => {
  const state = await setup(page);
  const upload = values => label(page,'目录文件').setInputFiles({
    name:'catalog.jsonl',mimeType:'application/json',buffer:Buffer.from(values.map(p => JSON.stringify(p)).join('\n'))
  });
  await upload(pages.slice(0,2));
  await expect(page.getByRole('alert')).toContainText('断页');
  await upload([{...pages[0],source:{spaceId:'plant-a',sourceInstanceId:local}}]);
  await expect(page.getByRole('alert')).toContainText('来源实例不符');
  const missing = {...pages[0],snapshotVersion:'6',totalPoints:1,items:pages[0].items.slice(0,1)};
  await upload([missing]);
  await expect(page.getByRole('alert')).toContainText('设备缺少');
  await expect(button(page,'核对一级映射')).toHaveCount(0);
  await upload(pages);
  await expect(panel(page)).toContainText('待映射 6 点');
  await expect(panel(page)).toContainText('新版');
  expect(state.writes).toHaveLength(0);
});

if (process.env.CATALOG_PEER_PYTHON) test('受控 HTTP 对端断页、重复投递、503、空目录和恢复',async ({page}) => {
  test.setTimeout(90000);
  const state = await setup(page);
  const token = randomUUID();
  for (const mode of ['gap','unavailable','duplicate','complete','empty']) {
    const peer = spawn(process.env.CATALOG_PEER_PYTHON,
      ['-B','-X','utf8','../build-support/local-integration/source_catalog_peer.py','--scenario',mode],
      {windowsHide:true,env:{...process.env,CATALOG_PEER_TOKEN:token}});
    try {
      state.peer = String((await once(peer.stdout,'data'))[0]).trim();
      state.token = token;
      state.requests = [];
      await button(page,'同步外部目录').click();
      if (mode==='gap' || mode==='unavailable') {
        await expect(page.getByRole('alert')).toContainText(mode==='gap'?'断页':'暂不可用');
        expect(state.requests.length).toBe(mode==='gap'?2:3);
      } else if (mode==='duplicate') {
        await expect(panel(page)).toContainText('待映射 6 点');
        expect(state.requests.length).toBe(4);
        await fill(page,'peer',3);
        await expect(panel(page)).toContainText('本地已确认 6 点');
      } else {
        await expect(panel(page)).toContainText(mode==='complete'?'同版重读':'本地保留 6 点');
        await expect(panel(page)).toContainText('待映射 0 点');
        await capture(page,'http-'+mode);
      }
    } finally {
      peer.kill();
    }
  }
  expect(state.writes).toHaveLength(1);
});
