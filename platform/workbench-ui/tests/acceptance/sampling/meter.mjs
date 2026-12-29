import assert from 'node:assert/strict';
import {expect} from '@playwright/test';

// 网页只读取当前运行获准的分段投影。通道收据中的未结条数和定稿电量由服务脚本核账。
export async function checkMeter(stages,data,{meter,space,graph,revision,plan,signed,recorded,report,out}){
  assert.ok(['history','timely'].includes(meter));
  assert.deepEqual(data,recorded);
  assert.deepEqual([data.hasMore,data.truncated,data.items.length],[false,false,4]);
  const timely=meter==='timely';
  const heads=timely?{source:5,delta:5,shift:7,day:7}:{source:9,delta:9,shift:13,day:11};
  const planned=new Set(plan.stages.map(s=>s.stageId));
  assert.deepEqual(planned,new Set(Object.keys(heads)));
  const select=stages.getByLabel('选择分区与分支');
  await expect(select.locator('option')).toHaveCount(4);
  const summary=stages.getByRole('group',{name:'分区提交与目标确认'});
  report.progress.stages=[];
  for(const {progress:p} of data.items){
    const {compute:c,window:w}=p;
    const node=w.context.nodeId;
    assert.ok(planned.delete(node));
    assert.deepEqual(w.context.graph,{spaceId:space,graphId:graph,graphRevision:revision});
    assert.deepEqual([c.stageId,c.partitionId,c.spaceId,c.runId,c.version,w.context.runId,c.committed],
      [node,'p0',space,plan.operationId,plan.version,plan.operationId,heads[node]]);
    assert.equal(c.ownerEpoch,signed.atDecision.origins.find(o=>o.stage===node).epoch);
    assert.deepEqual([c.unresolved,c.computeNanos,c.commitNanos,c.queue,p.backup,p.targets,w.attempts],
      [null,null,null,null,null,[],[]]);
    const option=select.locator('option').filter({hasText:node+' / p0'});
    await expect(option).toHaveCount(1);
    await select.selectOption(await option.getAttribute('value'));
    await expect(summary).toContainText(node+' / p0');
    await expect(summary).toContainText('计算头 '+heads[node]);
    await expect(summary).not.toContainText('累计确认');
    for(const text of ['计算耗时 未提供','提交耗时 未提供','备份 未观测']){
      await expect(stages).toContainText(text);
    }
    if(node==='source'){
      const next=timely?4:6;
      assert.deepEqual(p.source.lanes.map(l=>[l.deviceId,l.partition,l.next]),[['D1',0,next]]);
      await expect(stages).toContainText('设备 D1 · 来源分区 0 · 下一位置 '+next);
    }else{
      assert.equal(p.source,null);
      await expect(stages).not.toContainText('设备 D1');
    }
    if(node==='shift'||node==='day'){
      assert.deepEqual([w.branch,w.state,w.computation],timely?
        ['TIMELY','FINAL','COMMITTED']:['TIMELY','WAITING','NOT_COMMITTED']);
      assert.ok(w.cutoffMillis>=w.context.endMillis);
      await expect(summary).toContainText('及时分支 · '+(timely?'已定稿':'等待定稿'));
    }else{
      assert.deepEqual([w.branch,w.state,w.computation],['COMPLETE','FINAL','COMMITTED']);
      await expect(summary).not.toContainText('及时分支');
    }
    report.progress.stages.push({node,compute:c,source:p.source,window:w,targets:p.targets});
    await stages.screenshot({path:out+'/'+node+'.png'});
  }
  assert.equal(planned.size,0);
}
