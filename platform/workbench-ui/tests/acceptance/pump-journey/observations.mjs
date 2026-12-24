import {createHash} from 'node:crypto';
import {at,pressureFrames} from './sample.mjs';
import windows from './subscriptions.json' with {type:'json'};

const point={assetId:'P101',businessPointId:'P101.dp'};
// 点归属和依赖边为页面样本。观测来自 PressureSubscriptions 驱动的资产服务窗口。
export function pointObservation(index) {
  const upstream=['inlet','outlet'].map(role=>({
    from:{assetId:'P101',businessPointId:'P101.'+role},to:point,kind:'VALUE',role,
    graphId:'pressure',graphRevision:'7',nodeId:'output',field:'dp',bindingRevision:'3',phase:'BOUND'
  }));
  return {spaceId:'plant-a',point,directoryRevision:'9',source:'BOUND',upstream,downstream:[],
    restricted:false,bindingRevision:'3',activity:windows[index]};
}

const reading=value=>({value:String(value),unit:'MPa'});
const node=(nodeId,operatorType,state='NORMAL')=>({nodeId,operatorType,state});
function sample(ms,nodes,nodeId,members,reason,cause='NONE') {
  return {observedAt:at(ms),elapsedMillis:ms,instance:'RUNNING',commit:'COMMITTED',
    calculation:cause==='MISSING'?'WAITING':'NORMAL',delivery:'NONE',cause,reason,nodeId,nodes,
    members,expectedMembers:members.length,queues:[],sources:[],frames:[],recovery:[],deliveries:[],
    edges:nodes.slice(1).map(({nodeId},i)=>({edgeId:'link-'+i,from:{nodeId:nodes[i].nodeId,portId:'value'},
      to:{nodeId,portId:'sample'}}))};
}

function statistic({ms,members,mean}) {
  const missing=mean===null;
  const state=missing?'WAITING':'NORMAL';
  const average=node('mean','集合均值',state);
  if (!missing) average.reading=reading(mean);
  return sample(ms,[node('input','泵压差'),node('join','按机组关联',state),average,node('output','结果输出',state)],
    missing?'join':'mean',members.map(({value,...member})=>member),
    missing?'P061 到期，等待有效压差':'全员有效，机组均值已提交',missing?'MISSING':'NONE');
}

function run(mode,graphId,title,groupId,version,history,current) {
  return {operationId:mode+'-'+graphId,runScope:mode+'-run-'+graphId,graphId,title,groupId,version,
    latestVersion:version,ownerEpoch:'7',controlRevision:'4',actions:[],changes:[],history,
    eventId:graphId+'-'+groupId+'-'+current.elapsedMillis,...current};
}

// 页面只消费固定投影。各行独立保留自己的历史，H 只读取 V 的机组结果和原时间。
export function observations(mode,data,scope,confirmed=false) {
  const frames=pressureFrames(data,scope);
  const latest=frames.at(-1);
  const statistics=latest.map(({groupId},i)=>run(mode,'V','机组平均压差',groupId,'V3',
    frames.map(frame=>statistic(frame[i])),statistic(latest[i])));
  const producers=latest.flatMap(g=>g.members).filter(m=>m.assetId!=='P062');
  const producer=sample(16000,[node('input','进出口压力'),node('delta','同泵压差'),node('output','写入虚拟点')],
    'delta',producers.map(({value,...member})=>member),'P061 已恢复，按原时间更新压差');
  producer.sources=[{sourceInstance:data.assets[0].points[0].binding.stream.sourceInstanceId,sourcePartition:0,offset:'160'}];
  const u=run(mode,'U','同泵压差生产','U20','V2',[],producer);

  const mean=latest[1].mean;
  const member={assetId:'GB20',state:'VALID',lastValidAt:at(16000)};
  const expired=sample(15000,[node('input','机组平均压差','WAITING'),node('output','看板转发','WAITING')],
    'input',[{assetId:'GB20',state:'INVALIDATED',invalidReason:'UPSTREAM_EXPIRED',
      cause:{assetId:'P061',businessPointId:'P061.dp'},lastValidAt:at(12000)}],
    '已接管机组失效，本周期不发送','MISSING');
  const input={...node('input','机组平均压差'),reading:reading(mean)};
  const wait=sample(18000,[input,{...node('output','看板转发','WAITING_PERIOD'),nextDueAt:at(20000)}],
    'output',[member],'等待下一周期');
  const current=sample(20000,[input,node('output','看板转发',confirmed?'NORMAL':'UNKNOWN')],
    'output',[member],confirmed?'回执已确认':'目标 B 回执待确认',confirmed?'NONE':'UNKNOWN');
  const payload=JSON.stringify({groupId:'GB20',mean,sampleTime:member.lastValidAt});
  const payloadDigest='sha256:'+createHash('sha256').update(payload).digest('hex');
  current.delivery=confirmed?'ACKNOWLEDGED':'UNKNOWN';
  current.deliveryBacklog=confirmed?'0':'1';
  current.deliveries=['A','B'].map(targetId=>{
    const ack=targetId==='A'||confirmed;
    return {targetId,bindingVersion:'7',outputId:'GB20-16',effectId:mode+'-effect-'+targetId,
      attemptId:mode+'-try-'+targetId,payloadDigest,state:ack?'ACKNOWLEDGED':'UNKNOWN',
      receiptId:ack?'receipt-'+targetId:null};
  });
  const h=run(mode,'H','看板转发','GB20','V5',[expired,wait],current);
  return [u,...statistics,h];
}
