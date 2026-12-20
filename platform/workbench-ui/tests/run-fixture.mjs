const digest='sha256:'+'a'.repeat(64);
const time=ms=>new Date(Date.UTC(2026,11,20,4,0,0,ms)).toISOString();
const titles=['数据输入','成员关联','集合均值','结果输出'];
const ids=['input','associate','mean','output'];
const ports=[['reading','sample'],['members','collection'],['average','result']];
const edges=ports.map(([from,to],i)=>({edgeId:'wire-'+i,from:{nodeId:ids[i],portId:from},
  to:{nodeId:ids[i+1],portId:to}}));

function sample(elapsedMillis,cause,nodeId,reason) {
  const missing=cause==='MISSING';
  const state=elapsedMillis===14999?'VALID':missing?'EXPIRED':'RECOVERED';
  const lost=cause==='UNKNOWN';
  return {
    observedAt:time(elapsedMillis),elapsedMillis,cause,nodeId,reason,
    instance:'RUNNING',calculation:missing?'WAITING':cause==='FAILED'?'FAILED':'NORMAL',
    commit:lost?'UNCONFIRMED':'COMMITTED',delivery:lost?'UNKNOWN':cause==='PENDING'?'PENDING':'ACKNOWLEDGED',
    waitMillis:lost?'22000':missing?'0':cause==='PENDING'?'3000':null,
    nodes:ids.map((id,i)=>({nodeId:id,operatorType:titles[i],state:id===nodeId?
      cause==='FAILED'?'FAILED':'WAITING':'NORMAL'})),edges,
    members:[{assetId:'P101',state,lastValidAt:time(elapsedMillis>=16000?16000:0)},
      {assetId:'P102',state:'VALID',lastValidAt:time(elapsedMillis>=31000?30000:13000)}],
    queues:[{stageId:'associate',partitionId:'p0',depth:2,capacity:32,state:'NORMAL',waitMillis:'20'},
      {stageId:'mean',partitionId:'p0',depth:32,capacity:32,state:'BACKPRESSURE',waitMillis:'2100'}],
    sources:[{sourceInstance:'pumps-1',sourcePartition:0,offset:'702',nextPosition:'23'}],
    frames:[{stageId:'mean',partitionId:'p0',commitSeq:'3',frameDigest:digest,state:lost?'UNCONFIRMED':'COMMITTED'}],
    recovery:[{stageId:'mean',partitionId:'p0',recoverableSeq:'2',requiredSeq:'3',state:'GAP',gap:'3 增量缺失'}],
    deliveries:lost?['A','B'].map(targetId=>({targetId,bindingVersion:'7',outputId:'out-102',effectId:'effect-'+targetId,
      attemptId:'try-'+targetId,payloadDigest:digest,state:targetId==='A'?'UNKNOWN':'ACKNOWLEDGED',
      receiptId:targetId==='B'?'receipt-B':null})):cause==='PENDING'?[{targetId:'A',bindingVersion:'7',
        outputId:'out-101',effectId:'effect-pending',attemptId:null,payloadDigest:digest,state:'PENDING'}]:[]
  };
}
export function projection(seq=1) {
  const items=[
    ['MISSING','associate','P101 已到期，等待新读数'],
    ['PENDING','output','目标 A 等待发送'],
    ['UNKNOWN','output','目标 A 的回执尚未确认'],
    ['FAILED','mean','集合均值执行失败，输入超出量程']
  ].map(([cause,nodeId,reason],i)=>({
    operationId:'op-'+(i+1),groupId:'G'+(i+1),runScope:'run-'+(i+1),graphId:'temperature',
    title:'机组实时均温',version:i===2?'V4':'V3',latestVersion:'V4',ownerEpoch:'7',controlRevision:'4',
    changes:i===2?[]:['新增成员 P103','P102 绑定变更','新增目标 B'],actions:['PAUSE','STOP'],
    ...sample(i?18000:31000,cause,nodeId,reason),
    history:i?[]:[sample(14999,'NONE',null,''),sample(15000,cause,nodeId,reason),sample(16000,'NONE',null,'P101 恢复')]
  }));
  // 当前观测与历史末点分离，历史快照不能借用当前成员、回执或队列。
  return {spaceId:'plant',sequence:String(seq),observedAt:time(31000+seq),fresh:true,items};
}
