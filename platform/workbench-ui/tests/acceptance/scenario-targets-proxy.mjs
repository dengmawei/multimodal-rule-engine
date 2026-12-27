import {expect} from '@playwright/test';
import {writeFile,mkdir,copyFile} from 'node:fs/promises';
import {resolve} from 'node:path';

const evidence=resolve('../target/scenario-targets');
const region=page=>page.getByRole('region',{name:'场景发布目标'});
const article=(page,id)=>region(page).getByRole('article',{name:'目标 '+id,exact:true});
const click=(page,name)=>page.getByRole('button',{name,exact:true}).click();
const refs=['each','change','period','point'].map(id=>({id,bindingRevision:id==='each'?'4':'3'}));

export async function edit(page,root,graph){
  await mkdir(evidence,{recursive:true});
  await click(page,'结果输出视图');
  const ui=region(page);
  await ui.getByLabel('来源端口').selectOption('calc/row');
  const pick=ui.getByLabel('可选目标');
  await expect(pick.locator('option')).toHaveCount(5);
  await expect(pick).not.toContainText('outside');
  for(const {id} of refs){
    await pick.selectOption(id);
    await click(ui,'添加目标');
    const row=article(page,id);
    await expect(row.getByLabel('dp · FLOAT64 MPa')).toHaveValue('dp');
    if(id==='change'){
      await row.getByLabel('发布方式').selectOption('ON_CHANGE');
      await expect(ui.getByRole('button',{name:'应用目标并预检'})).toBeDisabled();
      await row.getByLabel('比较 dp').check();
    }
    if(id==='period'){
      await row.getByLabel('发布方式').selectOption('PERIODIC');
      await row.getByLabel('发布阶段').selectOption('UPDATES_AND_FINAL');
      await row.getByLabel('无新结果时重复有效值').check();
      await expect(row.getByLabel('周期（毫秒）')).toHaveValue('5000');
    }
  }
  await expect(article(page,'point').getByLabel('发布方式')).toHaveCount(0);
  await writeFile(resolve(root,'rotate'),'');
  const preview=()=>page.waitForResponse(r=>r.url()===graph+'/plan-preview');
  const rejected=preview();
  await click(ui,'应用目标并预检');
  const blocked=await (await rejected).json();
  expect(blocked.scenario.status).toBe('BLOCKED');
  expect(blocked.analysis.diagnostics).toContainEqual(expect.objectContaining({
    code:'TARGET_SCOPE_DENIED',nodeId:'outputs',fieldPath:'/targets/each'}));
  await expect(ui).toContainText('TARGET_SCOPE_DENIED · /targets/each');
  await expect(article(page,'each')).toContainText('换至 R4');
  await ui.screenshot({path:resolve(evidence,'revision.png')});
  const repaired=preview();
  await click(article(page,'each'),'换至 R4 并重检');
  const after=await (await repaired).json();
  expect(after.scenario.status).toBe('PRECHECKED');
  expect(after.scenario.targets).toEqual(refs);
  expect(after.analysis.status).toBe('PARTIAL');
  expect(after.analysis.plan).toBeNull();
  await expect(ui.getByRole('button',{name:'应用目标并预检'})).toBeEnabled();
  console.log('TARGET_SCOPE_DENIED /targets/each R3 -> R4',JSON.stringify(refs));
}

export async function readback(page,root,graph,auth,saved,submitted){
  const ui=region(page);
  await expect(ui).toContainText('修订 2');
  await expect(article(page,'each')).toContainText('each · R4');
  await expect(article(page,'change').getByLabel('比较 dp')).toBeChecked();
  await expect(article(page,'period').getByLabel('无新结果时重复有效值')).toBeChecked();
  await expect(article(page,'point')).toContainText('点值写入待复核');
  await article(page,'point').locator('summary').click();
  await expect(article(page,'point')).toContainText('P101.dp');
  await expect(article(page,'point')).toContainText('P101.inlet');
  await expect(article(page,'point')).toContainText('P102.outlet');
  await expect(page.getByRole('button',{name:'运行此修订'})).toHaveCount(0);
  await ui.screenshot({path:resolve(evidence,'readback.png')});
  const editor=JSON.parse(saved.editorStateJson);
  expect(editor.scenarioPlan.targets).toEqual(refs);
  const panel=editor.publicationPanel;
  expect(panel.nodeId).toBe('calc');
  expect(panel.portId).toBe('row');
  expect(panel.selections).toEqual(refs.map(({id,bindingRevision})=>({
    target:id,revision:bindingRevision,fields:{dp:'dp'},stage:id==='period'?'UPDATES_AND_FINAL':'FINAL_ONLY',
    mode:({change:'ON_CHANGE',period:'PERIODIC'})[id]??'EVERY_RESULT',
    compare:id==='change'?['dp']:[],periodMillis:id==='period'?5000:0,repeat:id==='period'
  })));
  const data={...submitted,expectedRevision:'2',saveId:'new-request'};
  const directory=await page.request.get(graph.replace('/graphs/graph','/output-targets'),auth);
  expect(directory.status()).toBe(200);
  const other=structuredClone(editor);
  other.scenarioPlan.targets[0]={id:'outside',bindingRevision:'3'};
  const outside=await page.request.post(graph+'/plan-preview',{...auth,data:{...data,editorStateJson:JSON.stringify(other)}});
  expect(outside.status()).toBe(200);
  const denied=await outside.json();
  expect(denied.scenario.status).toBe('BLOCKED');
  expect(denied.analysis.diagnostics).toContainEqual(expect.objectContaining({
    code:'TARGET_SCOPE_DENIED',nodeId:'outputs',fieldPath:'/targets/outside'}));
  await writeFile(resolve(root,'revoked'),'');
  for(const path of ['/plan-preview','/saves']){
    const noWrite=await page.request.post(graph+path,{...auth,data});
    expect(noWrite.status()).toBe(403);
    expect((await noWrite.json()).code).toBe('ACCESS_DENIED');
  }
  expect((await (await page.request.get(graph+'/revisions/2',auth)).json()).editorStateJson).toBe(saved.editorStateJson);
  await writeFile(resolve(evidence,'panel.json'),JSON.stringify(panel,null,2)+'\n');
  await copyFile(resolve(root,'calc.json'),resolve(evidence,'calc.json'));
  await writeFile(resolve(evidence,'directory.json'),await directory.body());
  console.log('outside BLOCKED /targets/outside, revoked preview/save 403 ACCESS_DENIED, unchanged R2');
}
