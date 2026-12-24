import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {filterRuns,emptyFilters,focusCounts,summarizeRuns} from '../../src/home/run-summary.js';
import {matchRun,targetNotice} from '../../src/home/run-target.js';
import {readPair,comparePairs} from '../../src/run/node-samples.js';
import {trialFrames} from '../acceptance/diagnosis-trial.mjs';

const read=name=>JSON.parse(readFileSync(new URL('../../../docs/run-joint/'+name+'.json',import.meta.url)));

test('实测运行按证据汇总，失效、身份错配或缺少原尝试时撤下关注',()=>{
  const report=read('browser'),audit=read('journal');
  const {MISSING:missing,UNKNOWN:unknown,homeReturn,receiptReturn}=report;
  for (const cause of ['MISSING','PENDING','UNKNOWN','FAILED']) {
    const row=report[cause];
    const {rows,counts}=summarizeRuns([row],true,0);
    assert.equal(counts.issue,1);
    assert.deepEqual(focusCounts(rows),{running:Number(row.instance==='RUNNING'),
      missing:Number(cause==='MISSING'),receipt:Number(cause==='UNKNOWN')});
    const expired=summarizeRuns([{...row,eventExpired:true}],true,0);
    assert.deepEqual(expired.counts,{all:1,issue:0,unknown:1});
  }
  for (const [row,link] of [[missing,homeReturn.target],[unknown,receiptReturn.link]]) {
    assert.equal(matchRun(row,link),true);
    assert.equal(targetNotice(row,link),'');
    assert.equal(matchRun({...row,version:row.latestVersion},link),false);
  }
  const {range,target}=receiptReturn;
  const filtered=row=>filterRuns(summarizeRuns([row],true,0).rows,{...emptyFilters(),range,target},'','');
  assert.equal(filtered(unknown).length,1);
  assert.equal(filtered({...unknown,deliveries:[{...unknown.deliveries[0],attemptId:null}]}).length,0);
  assert.equal(unknown.deliveries[0].attemptId,audit.attemptId);
  assert.equal(report.receiptId,audit.progress.receiptId.value);
  assert.equal(audit.target.applied.length,1);
  assert.equal(audit.target['put-requests'].length,1);
  assert.ok(report.seen.length>0&&report.seen.every(method=>method==='GET'));
});

test('隔离执行前后提交不变，核对位置与逐笔数值，截断报告不能推导一致',()=>{
  const audit=read('trial');
  assert.deepEqual(audit.before,audit.after);
  assert.equal(audit.otherLoopbackCalls,0);
  for (const [node,short,expected] of [['point',false,'PASSED'],['http',false,'FAILED'],['http',true,'INCONCLUSIVE']]) {
    const frames=trialFrames(node,short);
    const window=short?audit.short:audit.full;
    assert.notEqual(window.base.runScope,window.candidate.runScope);
    const pairs=frames.map(row=>readPair(row,row.nodes[0]));
    for (const side of ['base','candidate']) {
      const rows=audit[(short?'short':'result')+'-'+side+'-'+node];
      assert.equal(window[side].truncated,short);
      assert.deepEqual(rows,pairs.map((pair,i)=>({position:Number(pair.position),at:Date.parse(frames[i].observedAt),
        value:Number(side==='base'?pair.value:pair.candidate)})));
    }
    assert.equal(comparePairs(pairs,false),expected);
  }
});
