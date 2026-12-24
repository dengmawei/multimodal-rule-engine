import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {checkSamplingTrial} from '../../src/graph/sampling-trial.js';

// 默认读取归档，也可指定本轮 SamplingTrialJointIT 输出。必须连同同轮请求和隔离核账读取。
export function trialFrames(nodeId,short=false) {
  const read=name=>JSON.parse(readFileSync(process.env.DIAGNOSIS_TRIAL_DIR?
    join(process.env.DIAGNOSIS_TRIAL_DIR,'trial-'+name+'.json'):
    new URL('../../../docs/sampling/trial/'+name+'.json',import.meta.url)));
  const input=read('request');
  if (short) input.captureLimit=12;
  const report=checkSamplingTrial('pressure',input,read(short?'short':'result'));
  const isolation=read('isolation');
  assert.deepEqual(isolation.before,isolation.after);
  assert.equal(isolation.otherLoopbackCalls,0);
  const {base,candidate}=report;
  assert.equal(report.comparison,short?'INCONCLUSIVE':'DIFFERENT');

  // 仅映射同一输入位置和对象的结果。允许试算的页面授权、观察事件与操作名由测试提供。
  function values(side) {
    return side.evidence.observations.filter(r=>r.nodeId===nodeId&&r.objectId==='P101'&&
      r.port==='result'&&r.status==='PUBLISHED');
  }
  const left=values(base),right=values(candidate);
  assert.equal(left.length,short?1:5);
  assert.equal(left.length,right.length);
  return left.map((row,i)=>{
    const match=right[i];
    assert.equal(match.position,row.position);
    assert.equal(match.atMillis,row.atMillis);
    const graphId=report.graphId,groupId=row.objectId;
    const value=String(JSON.parse(row.fields).value);
    const other=String(JSON.parse(match.fields).value);
    const sample={position:String(row.position),inputDigest:base.evidence.fixtureDigest,value,unit:'MPa',
      coverage:base.complete?'COMPLETE':'PARTIAL'};
    const latestVersion='R'+candidate.version.graphRevision;
    // 隔离宿主完成 close 后才返回。这里只计本轮受控接收端的外写。
    sample.trial={...sample,nodeId,graphId,groupId,version:latestVersion,value:other,
      inputDigest:candidate.evidence.fixtureDigest,coverage:candidate.complete?'COMPLETE':'PARTIAL',
      operationId:'candidate',runScope:candidate.evidence.runScope,phase:'COMPLETED',releaseState:'RELEASED',
      truncated:candidate.evidence.truncated,externalWrites:isolation.otherLoopbackCalls,
      occurrences:right.filter(r=>r.position===row.position).length,
      assertionStatus:short?'INCONCLUSIVE':value===other?'PASSED':'FAILED'};
    return {graphId,groupId,operationId:'baseline',title:'压差隔离对照',runScope:base.evidence.runScope,
      version:'R'+base.version.graphRevision,latestVersion,ownerEpoch:'1',controlRevision:'1',
      actions:[],changes:[],eventId:'sample-window',history:[],instance:'RUNNING',cause:'NONE',reason:'',
      calculation:'NORMAL',commit:'COMMITTED',delivery:'NONE',nodeId,
      observedAt:new Date(row.atMillis).toISOString(),expectedMembers:1,members:[{assetId:groupId,state:'VALID'}],
      nodes:[{nodeId,operatorType:'结果输出',state:'NORMAL',samplingAllowed:true,reading:{value,unit:'MPa'},sample}],
      edges:[],sources:[],frames:[],queues:[],recovery:[],deliveries:[]};
  });
}
