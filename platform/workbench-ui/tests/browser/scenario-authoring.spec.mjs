import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {createHash} from 'node:crypto';
import {forms,scenarioForm} from '../fixtures/scenario-form.mjs';
import {meterScript} from '../fixtures/meter-trial.mjs';

let vite,origin;
test.beforeAll(async()=>{
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://localhost:'+vite.httpServer.address().port;
});
test.afterAll(async()=>{await vite?.close();});
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const panel=page=>page.getByRole('region',{name:'场景建图与预检'});

// 所有编辑、换组、保存及试算入口都经页面。路由仅模拟目录、建图、回读和预检的公开响应。
async function open(page,kind,{saved=false,deny=false,meterTrial=false}={}){
  const sample=scenarioForm(kind,['WINDOW','ALARM','METER'].includes(kind));
  const {edit,scenario}=sample;
  let plan;
  if(meterTrial){
    const graph=JSON.parse(edit.graphJson);
    graph.nodes.find(n=>n.nodeId==='source').operatorType='gewu.industrial.counter-source';
    edit.graphJson=JSON.stringify(graph);
    plan={graph:{spaceId:'plant',graphId:'blank',graphRevision:'1'},planFingerprint:'sha256:'+'c'.repeat(64),
      packageDigest:graph.nodes.find(n=>n.nodeId==='shift').packageDigest,resourceSnapshotId:'snapshot'};
  }
  const catalog=Object.entries(sample.request.packages).map(([operatorType,pin],i)=>({
    ...pin,operatorType,operationId:'op'+i,packageId:operatorType,packageVersion:'1.0.0',state:'AVAILABLE'
  }));
  const analysis={status:'PARTIAL',diagnostics:[],nodes:[],plan:null};
  const original={graphId:'original',revision:'7',title:'原规则',graphJson:edit.graphJson,editorStateJson:edit.editorStateJson,analysis};
  // 两图使用不同的计量范围和点码，相同的非默认班报等待值由建图响应返回。
  if(kind==='METER'&&!saved){
    const originalGraph=JSON.parse(edit.graphJson);
    for(const node of originalGraph.nodes){
      if(node.nodeId==='source')continue;
      const config=JSON.parse(node.configJson);
      if(node.nodeId==='shift')config.delayMillis=120000;
      node.configJson=JSON.stringify(config);
    }
    edit.graphJson=JSON.stringify(originalGraph);
    for(const node of originalGraph.nodes){
      if(node.nodeId!=='source')node.configJson=JSON.stringify({...JSON.parse(node.configJson),scopeId:'oldScope'});
    }
    original.graphJson=JSON.stringify(originalGraph);
  }
  const blank={graphId:'blank',revision:'0',title:'新规则',graphJson:JSON.stringify({nodes:[],edges:[],terminals:[]}),
    editorStateJson:'{}',analysis};
  const writes=[],reads=[];
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    const body=request.postDataJSON();
    if(request.method()==='POST')writes.push({path,body});
    else reads.push(path);
    if(path.endsWith('/operator-access'))return send({actorId:'alice',spaceId:'plant',graphWrite:true,manage:false,upload:false});
    if(path.endsWith('/catalog'))return send({items:catalog,nextAfter:null});
    if(path.endsWith('/descriptor'))return send({...catalog.find(c=>path.includes(c.packageDigest)),
      packageFormatVersion:'1.1-candidate',compatibility:{frontendBridgeMajor:1},
      frontend:{mode:'iframe',entry:'frontend/index.html',requestedCapabilities:[]}});
    if(path.endsWith('/graph-directory'))return send({items:[{graphId:original.graphId,title:original.title,
      revision:original.revision,analysisState:'PARTIAL'}],nextAfter:null});
    if(path.endsWith('/graphs'))return send({graphId:blank.graphId,resultRevision:'0',requestId:body.requestId});
    if(path.endsWith('/graphs/original'))return send(original);
    if(path.endsWith('/graphs/original/revisions/7')){
      if(deny==='forbidden')return send({code:'FORBIDDEN'},403);
      if(deny==='revision')return send({...original,revision:'8'});
      const editor=JSON.parse(original.editorStateJson);
      editor.scenarioPlan.selection.groupId='U02';
      editor.scenarioPlan.selection.roles.reading='oldReading';
      editor.scenarioPlan.selection.scopeId='oldScope';
      editor.scenarioPlan.targets=[{id:'oldTarget',bindingRevision:'2'}];
      return send({...original,editorStateJson:JSON.stringify(editor)});
    }
    if(path.endsWith('/graphs/blank')||path.endsWith('/graphs/blank/revisions/1'))return send(blank);
    if(path.endsWith('/scenario-forms')){
      if(!body)return send(forms);
      const {saveId,title,expectedRevision,selection}=body;
      const issue={code:'POINT_MISSING',severity:'ERROR',nodeId:'points',portId:'reading',fieldPath:'/members/P1/points/reading'};
      const editor=JSON.parse(edit.editorStateJson);
      editor.scenarioPlan.selection=selection;
      const missing=selection.roles.reading==='missing';
      return send({edit:{...edit,saveId,title,expectedRevision,editorStateJson:JSON.stringify(editor),
        graphJson:missing?scenarioForm(kind).edit.graphJson:edit.graphJson},diagnostics:missing?[issue]:[]});
    }
    if(path.endsWith('/plan-preview')){
      const graphId=path.split('/').at(-2);
      const raw=[graphId,body.expectedRevision,body.title,body.graphJson,body.editorStateJson].map(s=>s.length+':'+s).join('');
      const scope=JSON.parse(body.editorStateJson).scenarioPlan;
      return send({graphId,revision:body.expectedRevision,saveId:body.saveId,analysis,
        inputFingerprint:'sha256:'+createHash('sha256').update(raw).digest('hex'),
        scenario:{...scenario,groupId:scope.selection.groupId,editSequence:scope.editSequence}});
    }
    if(path.endsWith('/graphs/blank/saves')){
      Object.assign(blank,{revision:'1',graphJson:body.graphJson,editorStateJson:body.editorStateJson});
      return send({operationId:'save',saveId:body.saveId,graphId:'blank',expectedRevision:'0',phase:'COMMITTED',
        reason:null,waitingCode:null,resultRevision:'1',analysisState:'PARTIAL'});
    }
    if(meterTrial&&path.endsWith('/isolated-trial-plan'))return send({formatVersion:2,kind:'plan',data:{
      previewId:'trial',editSequence:0,plan,scope:'devices',requiredCapabilities:['KEYED_STATE_V1'],explanation:'双分支'}});
    if(path.endsWith('/isolated-trial-plan'))return send({code:'TRIAL_MATERIAL_MISSING'},409);
    return send({code:'FORBIDDEN'},403);
  });
  await page.goto(origin+'/?space=plant&view=graph'+(saved?'&graph=original&revision=7':''));
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill('x'.repeat(32));
  await button(page,'连接工作台').click();
  if(saved){
    await expect(panel(page)).toContainText('PRECHECKED');
    await button(page,'换组或重建').click();
  }else{
    await page.getByLabel('新规则名称').fill(blank.title);
    await button(page,'创建规则').click();
    await button(page,'选择场景').click();
    await panel(page).getByLabel('业务场景').selectOption(kind);
  }
  await expect(panel(page).getByLabel('机组 ID')).toBeVisible();
  return {reads,writes,sample,plan};
}

test('METER 画布分别显示两支截止，提交时撤权不得保留旧报告或发送原报',async({page})=>{
  const {writes,sample,plan}=await open(page,'METER',{meterTrial:true});
  const form=panel(page);
  await form.getByLabel('机组 ID').fill('U01');
  await form.getByLabel('表计范围').fill('meters');
  await form.getByLabel('范围版本').fill('1');
  await form.getByLabel('reading 点码').fill('reading');
  await button(page,'生成并预检').click();
  await expect(form).toContainText('PRECHECKED');
  await button(page,'保存草稿').click();
  await expect(form).toContainText('修订 1');
  await button(page,'隔离试算视图').click();
  await button(page,'核验隔离计划').click();
  const scriptJson=JSON.stringify(meterScript(sample.scenario.points));
  await page.getByLabel('离线样本与时钟脚本').setInputFiles({name:'meter.json',mimeType:'application/json',
    buffer:Buffer.from(JSON.stringify({plan,scriptJson}))});
  const canvas=page.getByRole('region',{name:'表计班次与自然日隔离核验'});
  await expect(canvas).toContainText('shift:P1.reading 截止');
  await expect(canvas).toContainText('day:P1.reading 截止');
  await button(page,'核对脚本').click();
  await button(page,'运行隔离试算').click();
  await button(page,'确认提交').click();
  await expect(canvas).toContainText('权限已撤回');
  await expect(canvas.getByRole('table')).toHaveCount(0);
  const sent=writes.filter(w=>w.path.endsWith('/isolated-trials'));
  expect(sent).toHaveLength(1);
  expect(sent[0].body.data).toEqual({request:{requestId:expect.any(String),base:plan.graph,action:'TRIAL'},
    plan,sampleVersion:'sample',clockScriptId:'clock',expectationId:'expected',outputMode:'ISOLATED'});
});

for(const [deny,reason] of [['forbidden','无权'],['revision','无法核对原规则修订'],[false,'']])
test('新规则按原修订选择参数模板，'+(deny?reason+'时阻断':'重新绑定后只保存新图'),async({page})=>{
  const {writes,sample}=await open(page,'METER',{deny});
  const form=panel(page);
  await expect(form.getByLabel('参数模板')).toBeVisible();
  await form.getByLabel('参数模板').selectOption({label:'原规则 · original · R7'});
  if(deny){
    await expect(form.getByRole('alert')).toContainText(reason);
    await expect(button(page,'生成并预检')).toBeDisabled();
    expect(writes.map(w=>w.path.split('/').pop())).toEqual(['graphs']);
    return;
  }
  await expect(form).toContainText('原组 U02');
  for(const label of ['机组 ID','reading 点码','表计范围','范围版本'])await expect(form.getByLabel(label)).toHaveValue('');
  await form.getByLabel('机组 ID').fill('U02');
  await form.getByLabel('reading 点码').fill('oldReading');
  await form.getByLabel('表计范围').fill('oldScope');
  await form.getByLabel('范围版本').fill('1');
  await expect(button(page,'生成并预检')).toBeDisabled();
  await form.getByLabel('机组 ID').fill('U01');
  for(const label of ['reading 点码','表计范围','范围版本'])await expect(form.getByLabel(label)).toHaveValue('');
  await form.getByLabel('reading 点码').fill('reading');
  await form.getByLabel('表计范围').fill('meters');
  await form.getByLabel('范围版本').fill('1');
  await button(page,'生成并预检').click();
  await expect(form).toContainText('PRECHECKED');
  const request=writes.find(w=>w.path.endsWith('/graphs/blank/scenario-forms')).body;
  await expect(form.getByLabel('班次等待')).toHaveValue('120000');
  expect(request.template).toEqual({graphId:'original',revision:'7'});
  expect(request.expectedRevision).toBe('0');
  expect(request.selection).toEqual(sample.request.selection);
  await button(page,'保存草稿').click();
  await expect(form).toContainText('修订 1');
  expect(writes.some(w=>w.path.includes('/graphs/original'))).toBe(false);
  const save=writes.find(w=>w.path.endsWith('/graphs/blank/saves')).body;
  expect(JSON.parse(save.editorStateJson).scenarioPlan.targets).toEqual([]);
  expect(JSON.stringify(writes)).not.toMatch(/oldTarget|oldScope|oldReading/);
});

for(const kind of ['METER','PRESSURE','WINDOW','ALARM','REALTIME','POWER'])test(kind+' 更换机组即清除现场输入，不触发写入',async({page})=>{
  const {writes,sample}=await open(page,kind,{saved:true});
  const form=panel(page);
  await form.getByLabel('机组 ID').fill('U02');
  for(const role of Object.keys(sample.request.selection.roles))await expect(form.getByLabel(role+' 点码')).toHaveValue('');
  if(kind==='METER'){
    await expect(form.getByLabel('表计范围')).toHaveValue('');
    await expect(form.getByLabel('范围版本')).toHaveValue('');
  }
  if(sample.request.selection.snapshotDigest)await expect(form.getByLabel('授权快照摘要')).toHaveValue('');
  await expect(button(page,'替换画布并预检')).toBeDisabled();
  expect(writes.map(w=>w.path.split('/').pop())).toEqual(['plan-preview']);
  await expect(form).toContainText('U01');
});

for(const kind of ['METER','WINDOW','ALARM','PRESSURE','REALTIME','POWER'])test(kind+' 空白建图核对来源并预检',async({page})=>{
  const {writes,sample,reads}=await open(page,kind);
  const form=panel(page);
  await form.getByLabel('机组 ID').fill('U01');
  if(sample.request.selection.snapshotDigest)
    await form.getByLabel('授权快照摘要').fill(sample.request.selection.snapshotDigest);
  if(kind==='METER'){
    await form.getByLabel('表计范围').fill('meters');
    await form.getByLabel('范围版本').fill('1');
    await form.getByLabel('reading 点码').fill('missing');
    await button(page,'生成并预检').click();
    await expect(page.getByRole('alert')).toContainText('/members/P1/points/reading');
    await expect(page.getByRole('alert')).toContainText('缺少测点绑定');
    await expect(button(page,'保存草稿')).toBeDisabled();
    await form.getByLabel('reading 点码').fill('reading');
  }
  await button(page,'生成并预检').click();
  await expect(form).toContainText('PRECHECKED');
  const generated=writes.findLast(w=>w.path.endsWith('/scenario-forms')).body;
  expect(generated.template).toBeNull();
  expect(generated.selection).toEqual(sample.request.selection);
  expect(generated.packages).toEqual(sample.request.packages);
  const previews=writes.filter(w=>w.path.endsWith('/plan-preview'));
  expect(previews.length).toBe(kind==='ALARM'?2:1);
  for(const {body} of previews)expect(JSON.parse(body.graphJson)).toEqual(JSON.parse(sample.edit.graphJson));
  if(['METER','WINDOW','ALARM'].includes(kind)){
    await page.locator('[data-node-id="source"] .graph-node-handle').click();
    await expect(button(page,'设置参数')).toBeDisabled();
    await expect(button(page,'移除节点及其连线')).toBeDisabled();
  }
  if(sample.request.selection.snapshotDigest){
    await page.locator('[data-node-id="source"] .graph-node-handle').click();
    await expect(button(page,'设置参数')).toBeEnabled();
  }
  await expect(button(page,'运行此修订')).toHaveCount(0);
  if(['WINDOW','ALARM','METER'].includes(kind)){
    if(kind==='METER')await expect(form).toContainText('班次与自然日分别核验截止');
    if(kind==='ALARM'){
      await expect(form).toContainText('核验整图计划与授权');
      await expect(form).not.toContainText('不支持完整告警计数链');
    }
    await button(page,'保存草稿').click();
    await expect(form).toContainText('修订 1');
    await button(page,'隔离试算视图').click();
    await button(page,'核验隔离计划').click();
    await expect(page.getByRole('alert')).toContainText('TRIAL_MATERIAL_MISSING');
    expect(reads.some(p=>p.endsWith('/graphs/blank/revisions/1/isolated-trial-plan'))).toBe(true);
    await expect(button(page,'运行隔离试算')).toHaveCount(0);
  }
});
