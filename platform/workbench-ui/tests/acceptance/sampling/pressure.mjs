import {readFileSync,writeFileSync} from 'node:fs';
import {chromium,expect} from '@playwright/test';
import assert from 'node:assert/strict';
import {checkMeter} from './meter.mjs';

const [out,port]=process.argv.slice(2);
const {space,graph,revision,phase,bearer,plan,receipts,signed,channel,meter,progress:recorded,
  attempts:probed}=JSON.parse(readFileSync(0,'utf8'));
const origin='http://127.0.0.1:'+port;
const approved=phase==='approved';
const revoked=phase==='revoked'||phase==='restarted';
const browser=await chromium.launch({channel:'chrome',headless:true});
const report={chrome:browser.version(),node:process.version,phase,calls:[],errors:[]};
const rule=meter?'managed-meter-reports-v1':'stage-planner-v1';
const stageCount=meter?4:5;
if(meter)report.meter=meter;

// 同轮脚本已核账原始尝试和订阅值。浏览器只比较实际获准的分段投影，不读通道或目标原文。
async function checkProgress(stages,data){
  assert.deepEqual(data,recorded);
  assert.equal(data.hasMore,false);
  assert.equal(data.truncated,false);
  assert.equal(data.items.length,5);
  const planned=new Set(plan.stages.map(stage=>stage.stageId));
  const nodes=new Map([['source',null],['join',null],['calc',null],['out0','A'],['out1','dp']]);
  const select=stages.getByLabel('选择分区与分支');
  await expect(select.locator('option')).toHaveCount(5);
  const summary=stages.getByRole('group',{name:'分区提交与目标确认'});
  report.progress.stages=[];
  for(const {progress:p} of data.items){
    const {compute:c,targets,window:{context,attempts}}=p;
    const node=context.nodeId,target=nodes.get(node);
    assert.ok(nodes.delete(node)&&planned.delete(c.stageId));
    assert.deepEqual(context.graph,{spaceId:space,graphId:graph,graphRevision:revision});
    assert.equal(context.runId,plan.operationId);
    assert.deepEqual([c.spaceId,c.runId,c.version,c.partitionId,c.committed,c.unresolved],
      [space,plan.operationId,plan.version,'p0',2,null]);
    assert.equal(c.ownerEpoch,signed.atDecision.origins.find(o=>o.stage===c.stageId).epoch);
    assert.deepEqual([c.queue,c.computeNanos,c.commitNanos,p.backup],[null,null,null,null]);
    const option=select.locator('option').filter({hasText:c.stageId+' / p0'});
    await expect(option).toHaveCount(1);
    await select.selectOption(await option.getAttribute('value'));
    await expect(summary).toContainText(node+' / p0');
    await expect(summary).toContainText('计算头 2');
    if(node==='source'){
      assert.deepEqual(p.source.lanes.map(l=>[l.deviceId,l.partition,l.next]),[['D101',0,2]]);
      await expect(stages).toContainText('设备 D101 · 来源分区 0 · 下一位置 2');
    }else{
      assert.equal(p.source,null);
      await expect(stages).not.toContainText('设备 D101');
    }
    for(const text of ['计算耗时 未提供','提交耗时 未提供','备份 未观测','检查点 未知']){
      await expect(stages).toContainText(text);
    }
    for(const title of ['计算提交','原始备份']){
      const lane=stages.getByRole('button',{name:new RegExp('^'+title)});
      await expect(lane.locator('b')).toHaveText('未提供');
    }
    assert.equal(targets.length,target?1:0);
    assert.equal(attempts.length,target?1:0);
    if(target){
      const [t]=targets,[a]=attempts;
      assert.deepEqual(probed.receipts.find(r=>r.original.targetId===target),a);
      await expect(stages).toContainText('原尝试 '+a.original.attemptId+' · 已发送 1 次 · 回执已确认');
      await expect(stages.getByRole('button',{name:/查证原尝试/})).toHaveCount(0);
      assert.deepEqual([t.targetId,t.bindingRevision,t.confirmed,t.backlog.items,t.backlog.oldestMillis,
        t.inFlight,t.unknown,p.projection.scanned],[target,'7',2,0,null,0,0,2]);
      assert.deepEqual([a.original.targetId,a.receipt,a.sendCount,a.allowedAction],[target,'CONFIRMED',1,'NONE']);
      const last=receipts.channel.effects.filter(e=>e.target===target&&e.operation==='SEND').at(-1);
      assert.deepEqual([a.original.effectId,a.original.attemptId],[last.effect,last.attempt]);
      const title='目标 '+target+' · 绑定 7';
      await expect(summary).toContainText(title+' · 累计确认 2 笔');
      const lane=stages.getByRole('button',{name:new RegExp('^'+title)});
      await expect(lane).toContainText('无积压');
      await lane.click();
      await expect(stages).toContainText('已确认 2 · 待发送 0 · 在途 0，其中回执未知 0');
      await expect(stages).toContainText('交付已扫描至 2');
    }
    report.progress.stages.push({node,source:p.source,compute:c,targets,attempts});
    await stages.screenshot({path:out+'/'+node+'.png'});
  }
}
try{
  const page=await browser.newPage({viewport:{width:1440,height:1000}});
  report.writes=[];
  page.on('request',req=>{
    if(new URL(req.url()).pathname.startsWith('/api/')&&req.method()!=='GET')report.writes.push(req.method());
  });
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
  if(revoked){
    // 从新连接重读原 START 与撤权决定。历史决定、当前受管状态和父运行摘要各自保留。
    const id=plan.operationId;
    const path=control+'/rules/'+rule+'/managed-runs/'+id;
    async function interrupted(response){
      assert.equal(response.status(),200);
      const data=await response.json();
      assert.equal(data.spaceId,space);
      const parent=data.items.filter(r=>r.operationId===id);
      assert.equal(parent.length,1);
      const [row]=parent;
      assert.deepEqual([row.graphId,row.graphRevision,row.planFingerprint,row.version,row.instance,row.controlRevision],
        [graph,revision,plan.planFingerprint,plan.version,'RUNNING','2']);
      assert.deepEqual([row.calculation,row.cause,row.managedRevision,row.actions],
        ['INTERRUPTED','MANAGED_INTERRUPTED','2',['STOP']]);
      assert.ok(!row.stageCurve&&!row.eventExpired&&!row.frames.length&&!row.history.length);
      return row;
    }
    report.parent=await interrupted(snapshot);
    const item=page.locator('button.obs-row').filter({hasText:id});
    await expect(item).toContainText('受管计算已中断');
    await expect(item).toContainText('父实例 · 运行中');
    await expect(item).not.toContainText('等待输入');
    const [refresh]=await Promise.all([read(control+'/runs'),button(page,'刷新观测').click()]);
    report.refreshed=await interrupted(refresh);
    await item.screenshot({path:out+'/'+phase+'-summary.png'});
    await page.getByText('受管运行与原命令查证',{exact:true}).click();
    const managed=page.getByRole('region',{name:'受管运行查证'});
    await managed.getByLabel('规则标识').fill(rule);
    await managed.getByLabel('运行标识').fill(id);
    for(const key of ['prepare','revoke']){
      await managed.getByLabel('原请求号').fill(key);
      const [lookup,now]=await Promise.all([read(path+'/commands/'+key),read(path),
        button(managed,'查证原意向').click()]);
      assert.equal(lookup.status(),200);
      assert.equal(now.status(),200);
      const original=await lookup.json(),current=await now.json();
      assert.deepEqual(original,receipts[key]);
      assert.deepEqual(current,receipts.revoke.atDecision);
      assert.deepEqual([current.activeVersion,current.revision,current.interrupted,current.allowedOperations],
        ['V1','2',true,[]]);
      if(key==='prepare'){
        assert.deepEqual(original,signed);
        assert.equal(original.result,'START');
        await expect(managed).toContainText('原请求 prepare · 启动 · 已确认');
        await expect(managed).toContainText('决定时修订 1');
      }else{
        assert.deepEqual([original.operation,original.result],['REVOKE','INTERRUPTED']);
        await expect(managed).toContainText('原请求 revoke · 紧急撤权 · 已确认');
      }
      await expect(managed).toContainText('当前版本 V1 · 控制修订 2');
      await expect(managed).toContainText('计算已中断');
      await expect(managed).toContainText('授权范围 无操作');
      await expect(button(managed,'确认受管命令')).toBeDisabled();
      report[key]=original;
      report.current=current;
      await managed.screenshot({path:out+'/'+phase+'-'+key+'.png'});
    }
    const stages=page.getByRole('region',{name:'运行阶段查询'});
    await stages.getByLabel('分段观测运行 ID').fill(id);
    const [res]=await Promise.all([read(control+'/runs/'+id+'/progress?after=0&limit=16'),
      button(stages,'查询分段进度').click()]);
    const after=await res.json();
    report.progress={status:res.status(),code:after.code};
    // 观察登记在撤权事务外回收。即使旧快照仍可读取，也不能覆盖已确认的中断。
    if(res.status()===404){
      assert.equal(after.code,'POINT_OBSERVATION_NOT_FOUND');
      await expect(stages).toContainText('未找到可见的运行或异常');
      await expect(stages.getByRole('slider')).toHaveCount(0);
    }else{
      assert.equal(res.status(),200);
      assert.deepEqual(after,recorded);
      await expect(stages).toContainText('已撤下中断前的分段快照');
      report.progress.unchanged=true;
    }
    await expect(stages.getByRole('slider')).toHaveCount(0);
    await stages.screenshot({path:out+'/'+phase+'-progress.png'});
    await item.click();
    const detail=page.getByRole('region',{name:'运行诊断',exact:true});
    await expect(detail).toContainText('受管计算已中断');
    await expect(detail).toContainText('受管修订 2');
    await expect(detail).not.toContainText('等待输入');
    await expect(detail.getByRole('slider')).toHaveCount(0);
    await expect(button(page,'停止规则')).toBeEnabled();
    await expect(page.getByRole('button',{name:/暂停规则|恢复规则|切换版本|回退版本/})).toHaveCount(0);
    await detail.screenshot({path:out+'/'+phase+'-detail.png'});
    await button(detail,'返回运行总览').click();
    await expect(item).toBeFocused();
    await expect(item).toContainText('受管计算已中断');
  }else if(!approved){
    const [response]=await Promise.all([read(release),query.click()]);
    report.denial=(await response.json()).code;
    assert.equal(response.status(),403);
    assert.equal(report.denial,meter?'METER_PUBLICATION_DENIED':'SAMPLING_PUBLICATION_DENIED');
    await expect(panel).toContainText('缺少发布许可');
    if(meter)await expect(panel).toContainText('该计量修订缺少发布许可');
    await expect(panel).not.toContainText('已取得获准计划');
    await expect(button(panel,'查看对应运行')).toHaveCount(0);
    await panel.screenshot({path:out+'/denied.png'});
  }else{
    const {operationId,version,planFingerprint}=plan;
    const dataAtLogin=await snapshot.json();
    assert.equal(dataAtLogin.spaceId,space);
    const rows=dataAtLogin.items.filter(item=>item.graphId===graph&&item.operationId===operationId);
    assert.equal(rows.length,1);
    const [row]=rows;
    const fields=['operationId','graphId','graphRevision','version','planFingerprint','instance','controlRevision',
      'groupId','runScope','calculation','cause','commit','delivery','ownerEpoch','latestVersion'];
    report.observation=Object.fromEntries(fields.map(k=>[k,row[k]]));
    assert.equal(row.version,version);
    assert.equal(row.runScope,operationId);
    assert.equal(row.controlRevision,'2');
    assert.equal(row.instance,'RUNNING');
    assert.equal(row.cause,'WAITING_INPUT');
    assert.equal(row.calculation,'WAITING');
    assert.equal(row.managedRevision,undefined);
    assert.ok(row.actions.includes('STOP'));
    // 定位依据必须来自当前空间的运行中父摘要，不从运行计划、原回执或撤权后的快照补值。
    assert.equal(row.graphRevision,revision);
    assert.equal(row.planFingerprint,planFingerprint);
    if(meter){
      assert.equal(dataAtLogin.fresh,true);
      assert.deepEqual([plan.graphId,plan.graphRevision],[graph,revision]);
      assert.match(row.planFingerprint,/^sha256:[0-9a-f]{64}$/);
      report.spaceId=dataAtLogin.spaceId;
    }
    assert.equal(row.commit,'NONE');
    assert.equal(row.delivery,'NONE');
    assert.equal(row.deliveries.length,0);
    assert.equal(row.frames.length,0);
    if(signed){
      // 独立查询签发时的决定及当前状态，不能用采样父运行的控制修订推算受管修订。
      const path=control+'/rules/'+rule+'/managed-runs/'+operationId;
      await page.getByText('受管运行与原命令查证',{exact:true}).click();
      const managed=page.getByRole('region',{name:'受管运行查证'});
      await managed.getByLabel('规则标识').fill(rule);
      await managed.getByLabel('运行标识').fill(operationId);
      await managed.getByLabel('原请求号').fill('prepare');
      const confirm=button(managed,'确认受管命令');
      await expect(confirm).toBeDisabled();
      const [lookup,now]=await Promise.all([read(path+'/commands/prepare'),read(path),
        button(managed,'查证原意向').click()]);
      assert.equal(lookup.status(),200);
      assert.equal(now.status(),200);
      const original=await lookup.json(),current=await now.json();
      assert.deepEqual(original,receipts.prepare);
      assert.deepEqual(original,signed);
      assert.deepEqual([original.requestId,original.operation,original.result,original.requestedRevision,
        original.requestedVersion,original.atDecision.activeVersion,original.atDecision.revision],
      ['prepare','START','START','0','V1','V1','1']);
      assert.equal(current.activeVersion,row.version);
      assert.equal(current.interrupted,false);
      assert.equal(current.revision,'1');
      assert.deepEqual(current.origins,original.atDecision.origins);
      assert.equal(current.origins.length,stageCount);
      const stages=new Set(plan.stages.map(stage=>stage.stageId));
      assert.equal(stages.size,stageCount);
      await expect(managed).toContainText('原请求 prepare · 启动 · 已确认');
      await expect(managed).toContainText('规则 '+rule+' · 运行 '+operationId);
      await expect(managed).toContainText('当前版本 V1 · 控制修订 1');
      await expect(managed.getByRole('article')).toHaveCount(stageCount);
      for(const p of current.origins){
        assert.ok(stages.delete(p.stage));
        assert.equal(p.partition,'p0');
        assert.equal(p.inheritedSequence,'0');
        assert.ok(BigInt(p.epoch)>0n);
        const part=managed.getByRole('article').filter({hasText:p.stage});
        await expect(part).toContainText(p.stage+' / p0');
        await expect(part).toContainText('代次 '+p.epoch+' · 继承提交序号 0');
      }
      await expect(confirm).toBeDisabled();
      await managed.screenshot({path:out+'/managed.png'});
      report.managed={rule,operationId,original,current,confirmDisabled:true};
      await page.getByText('受管运行与原命令查证',{exact:true}).click();
    }
    for(const id of ['publish','start']){
      await panel.getByLabel('原命令请求号').fill(id);
      const [candidate,original,head]=await Promise.all([read(release),read(point+'/commands/'+id),read(point),query.click()]);
      assert.deepEqual([candidate.status(),original.status(),head.status()],[200,200,200]);
      assert.deepEqual((await candidate.json()),{graphId:graph,graphRevision:revision,planFingerprint});
      const command=await original.json();
      assert.deepEqual(command,receipts[id]);
      const current=await head.json();
      assert.equal(current.operationId,operationId);
      assert.equal(current.run.version,version);
      assert.equal(current.run.planFingerprint,planFingerprint);
      if(meter){
        assert.deepEqual([command.graphId,command.graphRevision,command.planFingerprint],
          [row.graphId,row.graphRevision,row.planFingerprint]);
        assert.deepEqual([command.requestId,command.action,command.phase,command.effectiveOperation],
          [id,id.toUpperCase(),'CONFIRMED',id==='start'?operationId:null]);
        assert.equal(current.graphId,row.graphId);
        assert.equal(current.instance,row.instance);
        assert.equal(current.run.graphRevision,row.graphRevision);
        assert.equal(current.run.groupId,row.groupId);
        assert.equal(current.ownerEpoch,row.ownerEpoch);
        assert.equal(current.controlRevision,row.controlRevision);
        assert.deepEqual(current.run.targets,[]);
        assert.deepEqual(current.published.targets,[]);
        report.commands??={};
        report.commands[id]=command;
        report.run=current.run;
        if(id==='start'){
          await expect(panel).toContainText('启动实例 '+operationId);
          await expect(button(panel,'查看对应运行')).toBeVisible();
        }
      }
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
    if(channel){
      assert.equal(progress.status(),200);
      if(meter)await checkMeter(stages,data,{meter,space,graph,revision,plan,signed,recorded,report,out});
      else await checkProgress(stages,data);
    }else{
      if(progress.status()===404){
        await expect(stages).toContainText('未找到可见的运行或异常');
      }else{
        assert.equal(progress.status(),200);
        assert.deepEqual(data.items,[]);
        await expect(stages).toContainText('未记录阶段采样');
      }
      await expect(stages.getByRole('slider')).toHaveCount(0);
    }
    await page.getByRole('region',{name:'运行摘要'}).screenshot({path:out+'/summary.png'});
    // 列表仅用于断言原行和返回焦点。直接入口被隐藏时本轮必须失败。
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
    if(meter){
      await expect(item).toHaveAttribute('aria-current','true');
      await item.screenshot({path:out+'/returned.png'});
      report.navigation='direct';
    }
    report.returned={operationId,version,focused:true};
  }
  assert.deepEqual(report.errors,[]);
  assert.deepEqual(report.writes,[]);
  assert.ok(report.calls.every(([method])=>method==='GET'));
  const managedCalls=report.calls.filter(([,path])=>path.includes('/managed-runs/'));
  assert.equal(managedCalls.length,revoked?4:signed?2:0);
  assert.ok(report.calls.every(([,path])=>!path.includes('/attempts/')));
  assert.ok(report.calls.every(([,path])=>!path.endsWith('/channel')));
  report.passed=true;
}finally{
  writeFileSync(out+'/'+phase+'.json',JSON.stringify(report,null,2)+'\n');
  await browser.close();
}
