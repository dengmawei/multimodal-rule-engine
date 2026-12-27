import {readFileSync,writeFileSync} from 'node:fs';
import {chromium,expect} from '@playwright/test';
import assert from 'node:assert/strict';

const [out,port]=process.argv.slice(2);
const {space,graph,revision,phase,bearer,plan,receipts}=JSON.parse(readFileSync(0,'utf8'));
const origin='http://127.0.0.1:'+port;
const approved=phase==='approved';
const browser=await chromium.launch({channel:'chrome',headless:true});
const report={chrome:browser.version(),node:process.version,phase,calls:[],errors:[]};
try{
  const page=await browser.newPage({viewport:{width:1440,height:1000}});
  page.setDefaultTimeout(20000);
  page.on('pageerror',e=>report.errors.push(e.name));
  page.on('response',res=>{
    const path=new URL(res.url()).pathname;
    if(path.startsWith('/api/'))report.calls.push([res.request().method(),path,res.status()]);
  });
  const button=(locator,name)=>locator.getByRole('button',{name,exact:true});
  const control='/api/control/spaces/'+space;
  const point=control+'/point-rules/'+graph;
  const release='/api/workbench/spaces/'+space+'/graphs/'+graph+'/revisions/'+revision+'/scenario-publication';
  const read=path=>page.waitForResponse(res=>res.url()===origin+path&&res.request().method()==='GET',{timeout:100000});
  await page.goto(origin+'/?space='+space+'&view=run');
  await page.locator('#credential').fill(bearer);
  const [snapshot]=await Promise.all([read(control+'/runs'),button(page,'连接工作台').click()]);
  assert.equal(snapshot.status(),200);
  await page.getByText('采样发布与启动查证',{exact:true}).click();
  const panel=page.getByRole('region',{name:'采样发布查证'});
  await panel.getByLabel('采样规则标识').fill(graph);
  await panel.getByLabel('保存修订').fill(revision);
  const query=button(panel,'核对采样修订');
  if(!approved){
    const [response]=await Promise.all([read(release),query.click()]);
    report.denial=(await response.json()).code;
    assert.equal(response.status(),403);
    assert.equal(report.denial,'SAMPLING_PUBLICATION_DENIED');
    await expect(panel).toContainText('缺少发布许可');
    await expect(panel).not.toContainText('已取得获准计划');
    await expect(button(panel,'查看对应运行')).toHaveCount(0);
    await panel.screenshot({path:out+'/denied.png'});
  }else{
    const {operationId,version,planFingerprint}=plan;
    const rows=(await snapshot.json()).items.filter(item=>item.graphId===graph&&item.operationId===operationId);
    assert.equal(rows.length,1);
    const [row]=rows;
    const fields=['operationId','graphId','graphRevision','version','planFingerprint','instance','controlRevision',
      'groupId','runScope','calculation','cause','commit','delivery','ownerEpoch','latestVersion'];
    report.observation=Object.fromEntries(fields.map(k=>[k,row[k]]));
    assert.equal(row.version,version);
    assert.equal(row.instance,'RUNNING');
    assert.equal(row.graphRevision,revision);
    assert.equal(row.planFingerprint,planFingerprint);
    assert.equal(row.commit,'NONE');
    assert.equal(row.delivery,'NONE');
    assert.equal(row.deliveries.length,0);
    assert.equal(row.frames.length,0);
    for(const id of ['publish','start']){
      await panel.getByLabel('原命令请求号').fill(id);
      const [candidate,original,head]=await Promise.all([read(release),read(point+'/commands/'+id),read(point),query.click()]);
      assert.deepEqual((await candidate.json()),{graphId:graph,graphRevision:revision,planFingerprint});
      assert.deepEqual(await original.json(),receipts[id]);
      const current=await head.json();
      assert.equal(current.operationId,operationId);
      assert.equal(current.run.version,version);
      assert.equal(current.run.planFingerprint,planFingerprint);
      await expect(panel).toContainText(id==='publish'?'发布已确认':'启动已确认');
      await expect(panel).toContainText('实例版本 '+version);
      await panel.screenshot({path:out+'/'+id+'.png'});
    }
    const item=page.locator('button.obs-row').filter({hasText:operationId});
    await expect(item).toContainText('运行版 '+version);
    await expect(item).toContainText('暂无记录');
    const stages=page.getByRole('region',{name:'运行阶段查询'});
    await stages.getByLabel('分段观测运行 ID').fill(operationId);
    const [progress]=await Promise.all([read(control+'/runs/'+operationId+'/progress?after=0&limit=16'),
      button(stages,'查询分段进度').click()]);
    const data=await progress.json();
    report.progress={status:progress.status(),code:data.code,count:data.items?.length};
    if(progress.status()===404){
      await expect(stages).toContainText('未找到可见的运行或异常');
    }else{
      assert.equal(progress.status(),200);
      assert.deepEqual(data.items,[]);
      await expect(stages).toContainText('未记录阶段采样');
    }
    await expect(stages.getByRole('slider')).toHaveCount(0);
    await page.getByRole('region',{name:'运行摘要'}).screenshot({path:out+'/summary.png'});
    await button(panel,'查看对应运行').click();
    const detail=page.getByRole('region',{name:'运行诊断',exact:true});
    await expect(detail).toContainText('正式运行版 '+version);
    await expect(detail).toContainText(operationId);
    await expect(detail).toContainText('未提供分段曲线');
    await expect(detail).toContainText('交付 暂无记录');
    await detail.screenshot({path:out+'/detail.png'});
    await button(detail,'返回运行总览').click();
    await expect(item).toBeFocused();
    await expect(item).toContainText('运行版 '+version);
    report.returned={operationId,version,focused:true};
  }
  assert.deepEqual(report.errors,[]);
  assert.ok(report.calls.every(([method,path])=>method==='GET'&&!path.includes('/managed-runs/')));
  report.passed=true;
}finally{
  writeFileSync(out+'/'+phase+'.json',JSON.stringify(report,null,2)+'\n');
  await browser.close();
}
