import {chromium,expect} from '@playwright/test';
import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import {setTimeout as delay} from 'node:timers/promises';

const cfg=JSON.parse(await readFile(process.argv[2],'utf8'));
const graphPath=`/api/workbench/spaces/${cfg.spaceId}/graphs/${cfg.graphId}`;
const savePath=graphPath+'/saves';
const resultRevision=(BigInt(cfg.baseRevision)+1n).toString();
const facts={graphId:cfg.graphId,baseRevision:cfg.baseRevision,queries:[],saveCalls:0};
let browser,stage='connect';

try{
  browser=await chromium.launch({channel:'chrome',headless:true});
  const page=await browser.newPage({viewport:{width:1440,height:1060}});
  await page.goto(cfg.managementOrigin);
  await page.getByLabel('空间 ID').fill(cfg.spaceId);
  await page.getByLabel('测试访问凭据').fill(cfg.userToken);
  const connect=page.getByRole('button',{name:'连接工作台',exact:true});
  const graph=page.getByRole('button',{name:'规则编排',exact:true});
  const connectionError=page.getByText(/^连接未完成：/);
  await connect.click();
  await expect(graph.or(connectionError).first()).toBeVisible({timeout:25_000});
  if(await connectionError.isVisible()){
    const code=(await connectionError.innerText()).replace('连接未完成：','');
    assert.match(code,/^[A-Z0-9_]{1,80}$/);
    facts.connectError=code;
    assert.ok(['RESULT_UNKNOWN','PERSISTENCE_RESULT_UNKNOWN','PACKAGE_SERVICE_UNAVAILABLE'].includes(code));
    await connect.click();
  }
  await expect(graph).toBeVisible({timeout:25_000});
  stage='load-base-revision';
  await graph.click();
  await page.getByLabel('规则 ID',{exact:true}).fill(cfg.graphId);
  await page.getByRole('button',{name:'打开规则',exact:true}).click();
  const revision=page.getByTestId('graph-revision');
  await expect(revision).toHaveText('修订 '+cfg.baseRevision);
  await expect(page.getByText('7 个执行阶段 · 6 条阶段交换',{exact:true})).toBeVisible();

  stage='gateway-timeout';
  const title=page.getByLabel('规则名称',{exact:true});
  const submittedTitle='网格超时原保存 '+cfg.caseId;
  const laterTitle='查询期间的本地编辑 '+cfg.caseId;
  await title.fill(submittedTitle);
  page.on('request',request=>{
    if(request.method()==='POST'&&new URL(request.url()).pathname===savePath)facts.saveCalls++;
  });
  const gateway=page.waitForResponse(response=>response.request().method()==='POST'
    &&new URL(response.url()).pathname===savePath);
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();
  const timedOut=await gateway;
  assert.equal(timedOut.status(),504);
  assert.match(timedOut.headers()['content-type'],/^text\/html/i);
  assert.equal(new URL(timedOut.url()).origin,cfg.managementOrigin);
  facts.gatewayStatus=timedOut.status();
  facts.saveId=timedOut.request().postDataJSON().saveId;
  await expect(page.getByText('保存结果待确认',{exact:true})).toBeVisible();
  await expect(page.getByText(facts.saveId,{exact:true})).toBeVisible();
  await expect(revision).toHaveText('修订 '+cfg.baseRevision);
  await title.fill(laterTitle);

  stage='query-original-save';
  const queryPath=`/api/workbench/spaces/${cfg.spaceId}/graph-save-requests/${facts.saveId}`;
  async function queryOriginal(){
    const response=page.waitForResponse(value=>value.request().method()==='GET'&&new URL(value.url()).pathname===queryPath);
    await page.getByRole('button',{name:'查询原保存',exact:true}).click();
    const found=await response;
    facts.queries.push(found.status());
    assert.ok([200,404,503].includes(found.status()));
    if(found.status()!==200)return null;
    const row=await found.json();
    assert.equal(row.saveId,facts.saveId);
    assert.equal(row.graphId,cfg.graphId);
    if(facts.operationId)assert.equal(row.operationId,facts.operationId);
    facts.operationId=row.operationId;
    return row;
  }

  let row;
  const deadline=Date.now()+135_000;
  do{
    row=await queryOriginal();
    if(row)break;
    // 504 可能发生在服务端接纳之前。此时只查询，不重新提交草稿。
    await delay(4000);
  }while(Date.now()<deadline);
  assert.ok(row,'没有取得原保存的权威回执');
  facts.firstPhase=row.phase;

  stage='settle-original-save';
  for(let attempt=0;attempt<3&&row.phase==='PREPARING';attempt++){
    const response=page.waitForResponse(value=>value.request().method()==='POST'
      &&new URL(value.url()).pathname===queryPath+'/resume');
    await page.getByRole('button',{name:'接续原保存',exact:true}).click();
    const resumed=await response;
    assert.ok([200,202,503].includes(resumed.status()));
    if(resumed.status()===200){row=await resumed.json();break;}
    row=await queryOriginal()??row;
  }
  assert.equal(row.phase,'COMMITTED');
  assert.equal(row.saveId,facts.saveId);
  assert.equal(row.operationId,facts.operationId);
  assert.equal(row.resultRevision,resultRevision);
  facts.resultRevision=row.resultRevision;
  await expect(revision).toHaveText('修订 '+resultRevision);
  await expect(title).toHaveValue(laterTitle);
  assert.equal(facts.saveCalls,1);
  await page.screenshot({path:cfg.screenshot});

  stage='read-committed-draft';
  await page.getByRole('button',{name:'放弃修改并打开',exact:true}).click();
  await expect(revision).toHaveText('修订 '+resultRevision);
  await expect(title).toHaveValue(submittedTitle);
  await expect(page.getByText('7 个执行阶段 · 6 条阶段交换',{exact:true})).toBeVisible();
  facts.committedTitle=submittedTitle;
  facts.localEditPreserved=true;
  facts.completed=true;
}catch(error){
  facts.failedStage=stage;
  facts.errorType=error?.constructor?.name??'Error';
  await writeFile(cfg.privateFailureFile,String(error));
  process.exitCode=1;
}finally{
  await browser?.close();
  await writeFile(cfg.evidenceFile,JSON.stringify(facts,null,2));
}
