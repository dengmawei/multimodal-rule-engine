import {expect} from '@playwright/test';
import {writeFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';

// Chrome 经同一代理核对服务返回。仅保存分析结果，不落盘请求头、凭据和目录全文。
export async function checkExplanations(page,url,headers,doc,output){
  const save=(name,value)=>writeFileSync(join(output,name+'.json'),JSON.stringify(value,null,2));
  async function explain(graph,data,status=200){
    const response=await page.request.post(graph+'/plan-explanation',{headers,data,timeout:90000});
    const body=await response.json();
    assert.equal(response.status(),status,body.code);
    return body;
  }
  const {graphJson,editorStateJson,title,revision}=doc;
  const draft={saveId:crypto.randomUUID(),expectedRevision:revision,graphJson,editorStateJson,title};
  const scope=await explain(url,draft);
  assert.equal(scope.preview.analysis.status,'PARTIAL');
  assert.equal(scope.firstBlocker.code,'GRAPH_EMPTY');
  const {bindingCount,groups,producers,excluded}=scope.pressureScope;
  assert.equal(bindingCount,198);
  assert.deepEqual(groups.map(g=>[g.denominator,g.producerCount]),[[60,60],[40,39]]);
  assert.deepEqual(excluded,['P062']);
  assert.equal(producers.length,99);
  for(const row of producers){
    assert.equal(row.inlet,row.assetId+'.inlet');
    assert.equal(row.outlet,row.assetId+'.outlet');
    const index=Number(row.assetId.slice(1));
    assert.equal(row.seconds,index===61?30:index<=60?15:20);
    assert.equal(row.source,index===61?'单泵覆盖':index<=60?'方案默认':'机组继承');
  }
  save('pressure',scope);
  const stale=await explain(url,{...draft,expectedRevision:'1'},409);
  assert.equal(stale.code,'GRAPH_REVISION_CONFLICT');
  const changed=JSON.parse(editorStateJson);
  changed.pressureScope.members[0].points[0][1]='99';
  const mismatch=await explain(url,{...draft,editorStateJson:JSON.stringify(changed)},409);
  assert.equal(mismatch.code,'PRESSURE_SCOPE_CHANGED');
  assert.deepEqual(await (await page.request.get(url,{headers})).json(),doc);

  const click=name=>page.getByRole('button',{name,exact:true}).click();
  async function capture(path,action){
    const [reply]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(path),{timeout:90000}),action()]);
    const body=await reply.json();
    assert.ok(reply.ok(),body.code);
    assert.notEqual(body.analysis?.status,'FAILED');
    return {body,data:reply.request().postDataJSON()};
  }
  await page.keyboard.press('Escape');
  await click('切换 / 新建');
  await page.getByLabel('新规则名称').fill('机组驱动端均温');
  const created=await capture('/graphs',()=>click('创建规则'));
  const graph=url.slice(0,url.lastIndexOf('/')+1)+created.body.graphId;
  await page.locator('.temperature-sample summary').click();
  await click('从资产选点');
  await page.getByRole('combobox',{name:'机组',exact:true}).selectOption('G1');
  await page.getByRole('combobox',{name:'绑定快照'}).selectOption('1');
  await click('选择驱动端温度 · properties.de');
  for(const choice of await page.locator('.temperature-sample > label select').all())
    await choice.selectOption({index:1});
  await capture('/plan-preview',()=>click('添加四个节点'));
  for(const [from,to] of [['reading','sample'],['members','collection'],['average','result']]){
    await click('输出 '+from);
    await capture('/plan-preview',()=>click('输入 '+to));
  }
  await expect(page.locator('.wire')).toHaveCount(3);
  const saved=await capture('/saves',()=>click('保存草稿'));
  assert.equal(saved.body.phase,'COMMITTED');
  await expect(page.getByTestId('graph-revision')).toContainText('修订 1',{timeout:30000});
  await page.getByLabel('规则名称',{exact:true}).fill('机组驱动端均温 · 改名保留原线');
  const current=await capture('/plan-preview',()=>click('预览计划'));
  const comparison=await explain(graph,current.data);
  assert.deepEqual(comparison.preview,current.body);
  assert.equal(comparison.preview.analysis.status,'VALID');
  assert.equal(comparison.baselinePlanFingerprint,current.body.analysis.plan.planFingerprint);
  assert.equal(comparison.links.length,3);
  assert.ok(comparison.links.every(link=>link.status==='CONNECTED'));
  assert.deepEqual(comparison.impacts,[]);
  assert.equal(comparison.inputs[0].denominator,2);
  await expect(page.locator('.wire')).toHaveCount(3);
  save('temperature',comparison);
  const edited=JSON.parse(current.data.graphJson);
  edited.edges.find(e=>e.from.portId==='reading').from.portId='missing';
  const broken=await explain(graph,{...current.data,graphJson:JSON.stringify(edited)});
  assert.equal(broken.preview.analysis.status,'INVALID');
  assert.equal(broken.firstBlocker.code,'EDGE_SOURCE_PORT_NOT_FOUND');
  assert.equal(broken.firstBlocker.portId,'missing');
  save('rejections',{stale,mismatch,firstBlocker:broken.firstBlocker,impacts:broken.impacts});
  console.log('PASS preview comparison, revision, ports, bindings and denominators');
}
