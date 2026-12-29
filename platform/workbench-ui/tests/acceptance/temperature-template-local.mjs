// 由 TemperatureTemplateIT 启动。标准输入输出仅在测试进程内交换 MockMvc 请求和响应。
import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};

const lines=createInterface({input:process.stdin});
const incoming=lines[Symbol.asyncIterator]();
const next=async()=>JSON.parse((await incoming.next()).value);
const {digests,other}=await next();
const spaceId='plant-a';
const items=Object.entries(digests).map(([operatorType,packageDigest])=>{
  const {packageId,packageVersion}=guides[packageDigest];
  assert.equal(guides[packageDigest].operatorType,operatorType);
  return {operationId:packageId,packageId,packageVersion,operatorType,packageDigest,
    state:'AVAILABLE',selection:'LISTED',catalogGeneration:'1'};
});
const vite=await createServer({logLevel:'silent',server:{host:'127.0.0.1',port:0,hmr:false}});
await vite.listen();
const origin='http://localhost:'+vite.httpServer.address().port;
const browser=await chromium.launch({channel:'chrome',headless:true});
const page=await browser.newPage({viewport:{width:1440,height:900}});
page.setDefaultTimeout(30000);
const button=(name,where=page)=>where.getByRole('button',{name,exact:true});
const click=(name,where)=>button(name,where).click();
const dialog=page.getByRole('dialog');
const calls=[];
let phase='login';
let missing=true;
function assets(){
  const point={...other.template,name:'驱动端温度',type:'FLOAT64'};
  return {spaceId,writable:false,templates:[{templateId:'pump',revision:'1',points:[point]}],
    assets:other.members.map(assetId=>{
      const binding=other.bindings[assetId];
      return {assetId,revision:'1',templateId:'pump',points:[{...point,businessPointId:binding.businessPointId,
        binding:missing&&assetId==='P103'?null:{...binding,stream:other.stream.ref}}]};
    }),groups:[{groupId:'G2',revision:'1',members:other.members,snapshots:[other.ref]}]};
}

let tail=Promise.resolve();
async function routeApi(route){
  const req=route.request(),path=new URL(req.url()).pathname;
  const send=(json,status=200)=>route.fulfill({json,status});
  if(req.headers().authorization!=='Bearer '+'t'.repeat(40))return send({code:'UNAUTHENTICATED'},401);
  if(path.endsWith('/operator-access'))return send({actorId:'tester',spaceId,upload:false,manage:false,graphWrite:true});
  if(path.endsWith('/catalog'))return send({items,nextAfter:null});
  if(path.endsWith('/descriptor'))return send({...items.find(i=>path.includes(i.packageDigest)),
    packageFormatVersion:'1.1-candidate',compatibility:{frontendBridgeMajor:1},
    frontend:{mode:'iframe',entry:'frontend/index.html',requestedCapabilities:[]}});
  if(path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
  if(path.endsWith('/assets'))return send(assets());
  if(path.endsWith('/G2/comparison'))return send({before:other,groupRevision:'1',members:other.members,
    added:[],removed:[],bindingChanges:missing?['P103']:[],missing:missing?['P103']:[]});
  if(!path.startsWith('/api/workbench/spaces/plant-a/')||
    !/\/(graphs|graph-save-requests|scenario-|output-targets)/.test(path))return send({code:'FORBIDDEN'},403);
  const body=req.postDataJSON();
  process.stdout.write(JSON.stringify({path,body})+'\n');
  const {json,status}=await next();
  calls.push({path,body,json,status});
  if(path.endsWith('/publish')&&status===200)return route.abort();
  return send(json,status);
}
const matching=suffix=>calls.filter(r=>r.path.endsWith(suffix));
const last=suffix=>matching(suffix).at(-1);
async function save(){
  await expect(page.getByTestId('graph-analysis-status')).toHaveText('校验通过',{timeout:85000});
  await click('保存草稿');
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 1',{timeout:110000});
  assert.equal(last('/saves').json.analysisState,'VALID');
}
async function trial(second=false){
  await click('隔离试算',page.getByTestId('point-preview'));
  if(second){
    await dialog.locator('summary').click();
    const source=dialog.locator('textarea');
    await source.fill((await source.inputValue()).replaceAll('D1','D3'));
    await dialog.getByLabel(/逐条预期/).fill('无, 25, 30, 35');
  }
  await click('开始试算',dialog);
  await expect(page.getByTestId('trial-report')).toContainText('样本断言通过',{timeout:85000});
  const {json,body}=last('/point-trial');
  assert.equal(body.selectedNodeId,null);
  assert.equal(json.groupId,second?'G2':'G1');
  assert.deepEqual(json.steps.map(s=>s.meanC),[null,25,30,35]);
  assert.deepEqual(json.steps[1].output.targets,[second?{id:'B',bindingRevision:'8'}:{id:'A',bindingRevision:'7'}]);
  await click('关闭',dialog);
}

try{
  await page.route('**/workbench-runtime.json',r=>r.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',route=>tail=tail.then(()=>routeApi(route)));
  await page.goto(origin+'/?space=plant-a&view=graph');
  await page.getByLabel('空间 ID').fill(spaceId);
  await page.getByLabel('测试访问凭据').fill('t'.repeat(40));
  await click('连接工作台');
  phase='blank';
  await page.getByLabel('新规则名称').fill('机组实时均温');
  await click('创建规则');
  await page.locator('.temperature-sample summary').click();
  await click('添加四个节点');
  phase='edges';
  let count=0;
  for(const [from,to] of [['reading','sample'],['members','collection'],['average','result']]){
    // 端口提示依赖最新规划，不能用上一条连线的旧预览继续接线。
    await expect(page.getByTestId('graph-analysis-status')).toBeVisible({timeout:85000});
    await click('输出 '+from);
    await click('输入 '+to);
    await expect(page.getByTestId('graph-edge')).toHaveCount(++count);
  }
  phase='first-save';
  await save();
  phase='before-trial';
  await click('另存为模板草稿');
  await expect(dialog).toContainText('请对当前修订执行整图隔离试算');
  assert.equal(last('/scenario-template-review').json.code,'TEMPLATE_TRIAL_REQUIRED');
  await click('关闭',dialog);
  phase='first-trial';
  await trial();
  phase='review';
  await click('另存为模板草稿');
  await page.getByLabel('模板名称').fill('驱动端均温');
  await click('确认另存模板草稿');
  await expect(dialog).toContainText('尚未发布');
  const draft=last('/scenario-template-drafts').json;
  assert.equal(draft.planFingerprint,last('/point-trial').json.planFingerprint);
  assert.equal(draft.reportId,last('/scenario-template-review').json.trial.reportId);
  phase='publish-confirmation';
  assert.equal(matching('/publish').length,0);
  await expect(button('发布为新模板',dialog)).toBeVisible();
  await click('发布为新模板',dialog);
  assert.equal(matching('/publish').length,0);
  await click('确认发布新模板',dialog);
  phase='publish-recovery';
  await click('查证原请求',dialog);
  await expect(dialog).toContainText('已发布新模板');
  assert.equal(matching('/publish').length,1);
  assert.equal(last('/'+last('/publish').body.requestId).json.templateId,draft.templateId);
  await click('关闭回执',dialog);
  phase='apply';
  await click('场景模板');
  await page.getByRole('button',{name:new RegExp(draft.templateId)}).first().click();
  await page.getByLabel('模板修订').selectOption('1');
  await page.getByLabel('独立规则名称').fill('第二组均温');
  await click('生成独立草稿');
  await click('打开独立草稿');
  await expect(page.locator('.graph-node-handle')).toHaveCount(4);
  const id=last('/scenario-drafts').json.graphId;
  const initial=last('/graphs/'+id).json;
  assert.equal(initial.analysis.status,'PARTIAL');
  assert.doesNotMatch(initial.graphJson,/G1|P101|targets|snapshot|ruleVersion/);
  assert.deepEqual(initial.analysis.diagnostics.map(i=>i.nodeId),['input','associate','output']);
  assert.equal(JSON.parse(JSON.parse(initial.graphJson).nodes[1].configJson).validForMillis,15000);
  phase='missing';
  await page.locator('.graph-node-handle').nth(0).click();
  async function pick(label){
    await click(label);
    await page.getByRole('combobox',{name:'机组',exact:true}).selectOption('G2');
    await page.getByRole('combobox',{name:'绑定快照'}).selectOption('1');
  }
  await pick('从资产选点');
  await expect(page.getByText('缺少绑定 · P103')).toBeVisible();
  await expect(button('选择驱动端温度 · properties.de')).toHaveCount(0);
  missing=false;
  phase='rebind';
  await pick('刷新机组');
  await click('选择驱动端温度 · properties.de');
  await page.locator('.graph-node-handle').nth(3).click();
  for(const [label,value] of [['输出规则版本','V4'],['输出目标 ID','B'],['目标绑定修订','8']])
    await page.getByLabel(label).fill(value);
  await click('指定输出目标');
  phase='second-save';
  await save();
  phase='second-trial';
  await trial(true);
  assert.notEqual(last('/point-trial').json.graphId,draft.graphId);
  assert.notEqual(last('/point-trial').json.planFingerprint,draft.planFingerprint);
  phase='new-revision';
  await page.getByLabel('规则名称',{exact:true}).fill('第二组均温新修订');
  await expect(button('另存为模板草稿')).toBeDisabled();
  await click('保存草稿');
  await expect(page.getByTestId('graph-revision')).toHaveText('修订 2',{timeout:110000});
  assert.equal(last('/saves').json.analysisState,'VALID');
  await click('另存为模板草稿');
  await expect(dialog).toContainText('请对当前修订执行整图隔离试算');
  assert.equal(last('/scenario-template-review').json.code,'TEMPLATE_TRIAL_REQUIRED');
}catch(error){
  const lastCall=calls.at(-1);
  const codes=lastCall?.json.analysis?.diagnostics?.map(d=>d.code)??[];
  const line=error.stack?.match(/temperature-template-local.mjs:\d+/g)?.at(-1);
  const observed=calls.map(c=>c.path.split('/').at(-1)+'-'+c.status);
  process.stdout.write(JSON.stringify({failure:[phase,lastCall?.status,lastCall?.json.code,...codes,line,...observed].join(' ')})+'\n');
  process.exitCode=1;
}finally{
  lines.close();
  process.stdin.pause();
  await browser.close();
  await vite.close();
}
