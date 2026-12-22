import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {fillDebugFixture,openDebugEditor} from '../acceptance/debug-workspace.mjs';

const digest = 'sha256:'+'a'.repeat(64);
const tagged = '{"data":{"value":"9223372036854775807"},"kind":"int64"}';
const event = '{"eventId":"sample-1","trace":{},"value":{"change":"APPEND","entityKey":{"data":{"value":"D1"},"kind":"text"},"eventTime":{"data":{"epochSeconds":"1","nanoAdjustment":0},"kind":"timestamp"},"payload":{"data":{"values":{}},"kind":"object"},"quality":{"flags":["GOOD"],"origins":[]},"recordKind":"measurement"}}';
const step = (id,kind,values) => ({id,kind,partition:null,event:null,millis:null,afterData:null,mockArea:null,...values});
const fixture = {partitions:['D1'],rangeStartMillis:0,rangeEndMillis:60000,initialClockMillis:0,resultLimit:1,
  steps:[step('input','DATA',{partition:'D1',event}),step('mark','WATERMARK',{partition:'D1',millis:1234}),
    step('idle','INPUT_IDLE',{partition:'D1'}),step('resume','INPUT_RESUME',{partition:'D1'}),
    step('clock','ADVANCE_PROCESSING_TIME',{millis:5000,afterData:'input'}),
    step('release','RELEASE_MOCK_RESPONSE',{afterData:'input',mockArea:'装配区'}),step('end','INPUT_END',{partition:'D1'})],
  expected:[{recordKind:'result',entity:'D1',field:'amount',taggedValue:tagged,occurrences:1}]};
const binding = {nodeId:'lookup',operatorType:'lookup',catalogGeneration:'1',packageDigest:digest};
const ports = {input:{portId:'in',direction:'INPUT'},output:{portId:'out',direction:'OUTPUT'}};
const bindings = [{...binding,ports:[ports.input,ports.output]},{...binding,nodeId:'source',ports:[ports.output]},
  {...binding,nodeId:'sink',ports:[ports.input]}];
let vite,origin;
test.beforeAll(async () => {
  vite = await createServer({server:{host:'127.0.0.1',port:0}});
  await vite.listen();
  origin = 'http://127.0.0.1:'+vite.httpServer.address().port;
});
test.afterAll(async () => {await vite?.close();});

test('an incomplete source revision selects registered ports from another revision, and only certifies the node',async ({page})=>{
  const wrapperDigest = 'sha256:'+'b'.repeat(64), endpointDigest = 'sha256:'+'c'.repeat(64);
  const spec = {graphId:'partial',graphRevision:'1',planFingerprint:null,selectedNodeId:'lookup',fixture,
    nodeSample:{snapshotDigest:digest,boundaryGraphId:'boundary',boundaryRevision:'2',boundarySnapshotDigest:endpointDigest,
      sourceNodeId:'source',sourcePort:'out',inputPort:'in',outputPort:'out',sinkNodeId:'sink',sinkPort:'in'}};
  let saved;
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://localhost:59101'}}));
  await page.route(origin+'/api/**',async route=>{
    const path = new URL(route.request().url()).pathname, json=value=>route.fulfill({json:value});
    if (path==='/api/control/spaces/space/runs' && route.request().method()==='GET')
      return json({spaceId:'space',sequence:'1',observedAt:new Date().toISOString(),fresh:true,items:[]});
    if (path.endsWith('/operator-access')) return json({spaceId:'space',actorId:'writer',upload:false,manage:false,graphWrite:true});
    if (path.endsWith('/graph-directory')) return json({items:[],nextAfter:null});
    if (path.endsWith('/catalog')) return json({items:[],nextAfter:null});
    if (path.endsWith('/graphs/partial')) return json({graphId:'partial',revision:'1',title:'未完成规则',
      graphJson:JSON.stringify({nodes:[{...binding,configJson:'{}'}],edges:[]}),editorStateJson:'{}',analysis:{status:'PARTIAL',diagnostics:[]}});
    if (path.endsWith('/contract-report')) {
      const boundary = path.includes('/boundary/');
      return json({graphId:boundary?'boundary':'partial',revision:boundary?'2':'1',snapshotDigest:boundary?endpointDigest:digest,
        status:'INVALID',planEvidence:'NO_PLAN',planFingerprint:null,bindings:boundary?bindings.slice(1):[bindings[0]],diagnostics:[]});
    }
    if (path.includes('/debug-requests/')) {
      expect(route.request().postDataJSON()).toEqual(spec);
      saved = {sessionId:'node-session',requestId:path.split('/').at(-1),graphId:'partial',graphRevision:'1',snapshotDigest:digest,
        planFingerprint:wrapperDigest,fixtureDigest:digest,specDigest:digest,selectedNodeId:'lookup',originalPlanFingerprint:null,
        phase:'COMPLETED',driverCursor:7,version:11,runScope:'scope',operationId:'op',waitReason:null,releaseState:'RELEASED'};
      return json(saved);
    }
    if (path.endsWith('/report')) return json({session:saved,execution:'COMPLETED',assertionStatus:'PASSED',businessCompleteness:'COMPLETE',
      captureCompleteness:'COMPLETE',totalEffects:0,truncated:false,effects:[],assertions:[],limitations:[],
      evidence:{admitted:7,settled:7,committedFrames:4,confirmedFrames:4,heldReferences:0,releasedReferences:null}});
    throw new Error(path);
  });
  await openDebugEditor(page,{managementOrigin:origin,spaceId:'space',userToken:'U'.repeat(40),graphId:'partial',graphRevision:'1'});
  await fillDebugFixture(page,fixture,'lookup',spec.nodeSample);
  await page.getByRole('button',{name:'创建隔离会话'}).click();
  const session = page.getByRole('region',{name:'调试会话'});
  await expect(session).toContainText('单节点 · lookup');
  await expect(session.getByRole('button',{name:'从此图修订准备正式运行'})).toHaveCount(0);
  await page.getByRole('button',{name:'查看调试报告'}).click();
  const report = page.getByRole('region',{name:'调试报告'});
  await expect(report).toContainText('报告范围为节点 lookup');
  await expect(report.getByText('已释放引用',{exact:true}).locator('+ dd')).toHaveText('未取得证据');
  await expect(report.getByText('持有引用',{exact:true}).locator('+ dd')).toHaveText('0');
});

test('fixed revision, ordered steps, original commands, stale reads and restricted reports',async ({page}) => {
  let observationSequence=0;
  let submitted,created,reportRead,unblockReport,phase = 'CREATED',version = 0;
  const calls = [], unknownCommands = [];
  const session = id => ({sessionId:id,requestId:created,graphId:'rule',graphRevision:'3',snapshotDigest:digest,
    planFingerprint:digest,fixtureDigest:digest,specDigest:digest,phase,driverCursor:0,operationId:null,
    runScope:null,version,waitReason:null,releaseState:'HELD',selectedNodeId:'lookup',originalPlanFingerprint:digest});
  const report = id => ({session:session(id),execution:'RUNNING',assertionStatus:'UNKNOWN',businessCompleteness:'PARTIAL',
    captureCompleteness:'INCOMPLETE',totalEffects:2,truncated:true,effects:[{effectId:'e1',nodeId:'lookup',trigger:'DATA',eventPayload:null}],
    assertions:[{recordKind:'result',entity:'D1',field:'amount',expectedOccurrences:1,observedOccurrences:null,status:'UNKNOWN'}],
    limitations:['权限限制，部分字段不可见']});
  await page.route('**/workbench-runtime.json',route => route.fulfill({json:{pluginOrigin:'http://localhost:59101'}}));
  await page.route(origin+'/api/**',async route => {
    const request = route.request(),path = new URL(request.url()).pathname;
    calls.push([request.method(),path]);
    const json = value => route.fulfill({json:value});
    if (path==='/api/control/spaces/space/runs' && request.method()==='GET')
      return json({spaceId:'space',sequence:String(++observationSequence),observedAt:new Date().toISOString(),fresh:true,items:[]});
    if (path.endsWith('/operator-access')) return json({spaceId:'space',actorId:'writer',upload:false,manage:false,graphWrite:true});
    if (path.endsWith('/graph-directory')) return json({items:[],nextAfter:null});
    if (path.endsWith('/catalog')) return json({items:[],nextAfter:null});
    if (path.endsWith('/graphs/rule')) return json({graphId:'rule',revision:'3',title:'调试图',
      graphJson:JSON.stringify({nodes:[{...binding,configJson:'{}'}],edges:[]}),editorStateJson:'{}',analysis:{status:'PARTIAL',diagnostics:[]}});
    if (path.endsWith('/contract-report')) return json({graphId:'rule',revision:'3',snapshotDigest:digest,status:'VALID',
      planEvidence:'FROZEN_PLAN',planFingerprint:digest,bindings,diagnostics:[]});
    if (path.includes('/debug-requests/') && request.method()==='POST') {
      submitted = request.postDataJSON();
      created = path.split('/').at(-1);
      return route.abort('failed');
    }
    if (path.endsWith('/debug-requests/'+created)) return json(session('session-A'));
    if (path.endsWith('/advance')) {
      unknownCommands.push(request.postDataJSON());
      if (unknownCommands.length===1) return route.abort('failed');
      version++; phase='RUNNING';
      return json(session('session-A'));
    }
    if (path.endsWith('/cancel')) {
      expect(request.postDataJSON().expectedVersion).toBe(version);
      version++;phase='CANCELLED';
      return json(session('session-B'));
    }
    if (path.endsWith('/session-A/report')) {
      reportRead();
      await new Promise(resolve => {unblockReport=resolve;});
      return json(report('session-A'));
    }
    if (path.endsWith('/session-B/report')) return json(report('session-B'));
    if (path.endsWith('/session-B/inputs')) return route.fulfill({status:403,json:{code:'DEBUG_INPUT_FORBIDDEN'}});
    if (path.endsWith('/session-B')) return json(session('session-B'));
    throw new Error('Unexpected request '+path);
  });
  await openDebugEditor(page,{managementOrigin:origin,spaceId:'space',userToken:'U'.repeat(40),graphId:'rule',graphRevision:'3'});
  await fillDebugFixture(page,fixture,'lookup');
  await page.getByRole('button',{name:'创建隔离会话'}).click();
  await expect(page.getByRole('alert')).toContainText('结果待确认');
  expect(submitted).toEqual({graphId:'rule',graphRevision:'3',planFingerprint:digest,selectedNodeId:'lookup',fixture,
    nodeSample:{snapshotDigest:digest,boundarySnapshotDigest:digest,boundaryGraphId:'rule',boundaryRevision:'3',
      sourceNodeId:'source',sourcePort:'out',inputPort:'in',outputPort:'out',sinkNodeId:'sink',sinkPort:'in'}});
  await page.getByRole('button',{name:'查询原调试请求'}).click();
  const panel = page.getByRole('region',{name:'调试会话'});
  await expect(panel).toContainText('session-A');
  await page.getByRole('button',{name:'推进一步'}).click();
  await expect(page.getByRole('alert')).toContainText('结果待确认');
  await page.getByRole('button',{name:'重试原调试命令'}).click();
  await expect(panel).toContainText('会话版本 1');
  expect(unknownCommands).toHaveLength(2);
  expect(unknownCommands[0]).toEqual(unknownCommands[1]);
  expect(unknownCommands[0].expectedVersion).toBe(0);

  const started = new Promise(resolve => {reportRead=resolve;});
  await page.getByRole('button',{name:'查看调试报告'}).click();
  await started;
  await page.getByLabel('查回标识').fill('session-B');
  await page.getByRole('button',{name:'查回调试',exact:true}).click();
  await expect(panel).toContainText('session-B');
  const oldReport = page.waitForResponse(r=>r.url().endsWith('/session-A/report'));
  unblockReport();
  await oldReport;
  await expect(panel).not.toContainText('session-A');
  await expect(page.getByRole('region',{name:'调试报告'})).toHaveCount(0);
  await page.getByRole('button',{name:'查看调试报告'}).click();
  const shown = page.getByRole('region',{name:'调试报告'});
  await expect(shown).toContainText('捕获明细已截断');
  await expect(shown).toContainText('采集完整性');
  await expect(shown).toContainText('权限限制，部分字段不可见');
  await page.getByRole('button',{name:'查看固定输入'}).click();
  await expect(page.getByRole('alert')).toContainText('无权');
  await expect(page.getByRole('region',{name:'已授权的固定输入'})).toHaveCount(0);
  await page.getByRole('button',{name:'取消调试'}).click();
  await expect(panel).toContainText('已取消');
  await page.getByRole('button',{name:'从此图修订准备正式运行'}).click();
  await expect(page.getByText('本次启动绑定已保存的修订 3。')).toBeVisible();
  await expect(page.getByText('暂无可见运行。')).toBeVisible();
  expect(calls.some(([method,path])=>method==='POST' && (path.includes('/sample-starts') || path.includes('/saves')))).toBe(false);
});
