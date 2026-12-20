import {chromium,expect} from '@playwright/test';
import {readFileSync,writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';

const {number,snapshot,token,facts,output}=JSON.parse(readFileSync(0,'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const viewport={width:1440,height:960};
const context=await browser.newContext({viewport,recordVideo:{dir:output,size:viewport}});
const page=await context.newPage();
const button=name=>page.getByRole('button',{name,exact:true});
const node=index=>page.locator('.graph-node-handle').nth(index);
const fields=page.locator('.graph-detail > .field-list strong');
const click=async name=>button(name).click();
const report={snapshot:snapshot.ref,members:snapshot.members,previews:[]};
const previews=[];
page.on('response',response=>{
  if(response.url().endsWith('/plan-preview'))previews.push(response.json().then(data=>{
    const graph=JSON.parse(response.request().postDataJSON().graphJson);
    const {status,nodes,diagnostics}=data.analysis;
    const row={status,diagnostics,graph,ports:nodes.map(n=>({nodeId:n.nodeId,ports:n.ports}))};
    report.previews.push(row);
    console.log(status,diagnostics.map(d=>d.code).join(','),nodes.length);
    return row;
  }));
});
async function preview(action){
  const next=page.waitForResponse(r=>r.url().endsWith('/plan-preview'),{timeout:90000});
  await action();
  const response=await next;
  assert.equal(response.status(),200);
  const row=await previews.at(-1);
  await expect(page.getByTestId('graph-analysis-status')).toBeVisible();
  assert.notEqual(row.status,'FAILED','planning transport unavailable');
  return row;
}
async function selectPoint(){
  await click('从资产选点');
  await page.getByRole('combobox',{name:'机组',exact:true}).selectOption('G1');
  await page.getByRole('combobox',{name:'绑定快照'}).selectOption('1');
  await click('选择驱动端温度 · properties.de');
}
async function connect(from,to,index,expected){
  const row=await preview(async()=>{
    await click('输出 '+from);
    await click('输入 '+to);
  });
  await node(index).click();
  await expect(fields).toHaveCount(expected.length);
  assert.deepEqual((await fields.allTextContents()).sort(),expected.sort());
  return row;
}
try{
  await page.goto('http://127.0.0.1:'+number);
  await page.getByLabel('空间 ID').fill(snapshot.ref.spaceId);
  await page.locator('#credential').fill(token);
  await click('连接工作台');
  await click('规则编排');
  await page.getByLabel('新规则名称').fill('G1 驱动端实时均温');
  await click('创建规则');
  await page.locator('.temperature-sample summary').click();
  await selectPoint();
  for(const choice of await page.locator('.temperature-sample > label select').all()){
    await expect(choice.locator('option')).toHaveCount(2);
    await choice.selectOption({index:1});
  }
  await expect(page.locator('.temperature-sample')).toContainText('P101、P102 共用一个 reading');
  const initial=await preview(()=>click('添加四个节点'));
  await expect(button('输出 reading')).toHaveCount(1);
  const [input,association]=initial.graph.nodes.map(n=>JSON.parse(n.configJson));
  assert.deepEqual(input.snapshot,snapshot.ref);
  assert.deepEqual(association.snapshot,input.snapshot);
  assert.deepEqual(association.members,snapshot.members);
  assert.equal(input.sourceInstanceId,snapshot.stream.ref.sourceInstanceId);
  await node(1).click();
  await expect(fields).toHaveCount(0);
  await click('输出 reading');
  await click('输入 collection');
  await expect(page.getByRole('alert').filter({hasText:'缺少成员集合'})).toBeVisible();
  await expect(page.getByTestId('graph-edge')).toHaveCount(0);
  await page.screenshot({path:output+'/incompatible.png'});
  await connect('reading','sample',1,['groupId','assetId','businessPointId','partition','position','subItem','temperature']);
  await connect('members','collection',2,['groupId','members']);
  const linked=await connect('average','result',3,['groupId','mean','memberCount']);
  assert.deepEqual(linked.graph.edges.map(e=>[e.from.portId,e.to.portId]),
    [['reading','sample'],['members','collection'],['average','result']]);
  await page.screenshot({path:output+'/linked.png'});
  await node(0).click();
  const missing=await preview(()=>click('移除草稿绑定'));
  assert.deepEqual(missing.graph.nodes.slice(1),linked.graph.nodes.slice(1));
  assert.deepEqual(missing.graph.edges,linked.graph.edges);
  assert.equal(JSON.parse(missing.graph.nodes[0].configJson).snapshot,undefined);
  await expect(button('输出 reading')).toHaveCount(0);
  for(const i of [1,2,3]){
    await node(i).click();
    await expect(fields).toHaveCount(0);
  }
  await page.getByRole('button',{name:/定位首个问题.*reading.*properties.de/}).click();
  await expect(node(0)).toBeFocused();
  await page.screenshot({path:output+'/missing.png'});
  const repaired=await preview(selectPoint);
  assert.deepEqual(repaired.graph,linked.graph);
  assert.deepEqual(repaired.ports,linked.ports);
  await node(2).click();
  await expect(fields).toHaveCount(2);
  assert.deepEqual((await fields.allTextContents()).sort(),['groupId','members']);
  writeFileSync(facts,JSON.stringify(report));
  console.log('verified',report.previews.length,'previews and exact draft recovery');
}catch(error){
  await page.screenshot({path:output+'/failure.png'});
  writeFileSync(output+'/partial.json',JSON.stringify(report));
  throw error;
}finally{
  await context.close();
  await page.video().saveAs(output+'/canvas.webm');
  await page.video().delete();
  await browser.close();
}
