import {readFileSync} from 'node:fs';
import {handover} from '../transfer-fixture.mjs';

const json=path=>JSON.parse(readFileSync(new URL('../../../'+path,import.meta.url),'utf8'));
export const reviews=json('contract-json/src/test/resources/workbench/v2/reviews.json');
export const {calendar}=json('execution-plan/src/test/resources/operator-admission/v1/shift.json').window;

// 只用上游原件作字段来源。偏好组合和完整接管决定为浏览器独立样本，未在控制服务执行。
export function release(baseFingerprint,spaceId='demo',graphId='temperature',graphRevision='8'){
  const choices=['BALANCED','LOW_LATENCY','HIGH_THROUGHPUT','RESOURCE_SAVING'].map((preference,index)=>{
    const review=structuredClone([reviews.TARGET,reviews.TIME_POLICY,reviews.LAYOUT,reviews.TARGET_DENIED][index]);
    const candidate=review.data.candidate;
    candidate.graph={spaceId,graphId,graphRevision};
    candidate.planFingerprint='sha256:'+'abcd'[index].repeat(64);
    return {preference,review,calendar,targets:['A R4'],reportId:index%2===0?'previous-report':null};
  });
  return {baseFingerprint,actions:['PUBLISH','START'],choices};
}

export function migrating(confirmed=false){
  const row=handover({confirmed});
  row.transfer.partitionReceipt=true;
  row.ROLLBACK.continuity={
    controlRevision:row.controlRevision,ownerEpoch:row.ownerEpoch,mode:'MOVE',approved:true,
    calendar:{branch:'shift',from:'V4',to:'V3',commonBoundary:'2026-01-18T08:00:00+08:00'},
    pending:[],partitions:row.transfer.partitions.map(({stageId,partitionId,nextPosition},index)=>({
      stageId,partitionId,nextPosition,fromWorker:'worker-1',toWorker:index?'worker-1':'worker-2'
    }))
  };
  return row;
}

// 回退只改变版本与持有者。旧版已提交但未输出的一帧仍计入下一计算位置。
export function rollback(before){
  const row=structuredClone(before);
  const transfer=row.transfer;
  for(const part of transfer.partitions){
    transfer.segments.push({...part,epoch:row.ownerEpoch,version:row.version,deliveries:[]});
    part.startPosition=part.nextPosition;
    part.commitSeq='0';
    delete part.lastPosition;
    delete part.stateOnly;
  }
  delete row.ROLLBACK;
  return {...row,ownerEpoch:'3',controlRevision:'5',version:'V3',actions:[]};
}
