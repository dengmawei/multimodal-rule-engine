import {readFileSync} from 'node:fs';
import {pressureRun} from '../pressure-diagnosis.mjs';

const load=name=>readFileSync(new URL('../../../docs/temperature-capacity/pipeline/hour/'+name,import.meta.url),'utf8');

// 从原逐秒曲线独立提取每分钟同一时刻的四个位置。精确截止只取摘要，不用 deadline 采样替代。
export function archiveFixture() {
  const minutes=[];
  const lines=load('curve.csv').trim().split(/\r?\n/).slice(1);
  for (const line of lines) {
    const [timeUs,phase,,source,committed,A,B]=line.split(',');
    if (phase!=='load') continue;
    const minute=Math.floor(Number(timeUs)/60000000);
    const point={timeUs,source,committed,A,B};
    const gap=p=>Number(p.source)-Math.min(Number(p.A),Number(p.B));
    if (!minutes[minute]||gap(point)>gap(minutes[minute])) minutes[minute]=point;
  }
  const s=JSON.parse(load('summary.json'));
  return {spaceId:'plant',archiveId:'hour-130',protocol:'DUAL_PREFIX_HOUR',minutes,
    deadline:{planned:String(s.planned),source:String(s.deadlineReceived),committed:String(s.deadlineCommitted),
      A:String(s.targets.A.deadlineAck),B:String(s.targets.B.deadlineAck)}};
}

// 独立固定响应。目标 B 有 489 笔待发送、1 笔原尝试未知，查证后只推进该笔。
export function stagedRun({slow=false,confirmed=false}={}) {
  const row=pressureRun();
  const mean=row.nodes.find(n=>n.nodeId==='mean');
  Object.assign(row,{graphRevision:'3',planFingerprint:'sha256:'+'1'.repeat(64),history:[],
    title:slow?'慢目标演练':'提交积压演练'});
  const [a,b]=row.deliveries;
  b.attemptId='B-4511';
  if (!slow||confirmed) {
    Object.assign(b,{state:'ACKNOWLEDGED',receiptId:'receipt-B',waitMillis:'0'});
    Object.assign(row,{cause:'NONE',delivery:'ACKNOWLEDGED',reason:'',waitMillis:null});
    row.nodes.find(n=>n.nodeId==='output').state='NORMAL';
  }
  if (!slow) {
    Object.assign(row,{cause:'BACKPRESSURE',nodeId:'mean',reason:'计算等待提交',waitMillis:'2100',
      queues:[{stageId:'compute',partitionId:'p0',depth:32,capacity:32,state:'BACKPRESSURE',waitMillis:'2100'}]});
    mean.state='BACKPRESSURE';
  }
  const pending=confirmed?489:490;
  row.deliveryBacklog=String(slow?pending:0);
  const {operationId,graphId,runScope,version,ownerEpoch,groupId,eventId,graphRevision}=row;
  const context={spaceId:'plant',operationId,graphId,runScope,version,ownerEpoch,groupId,eventId,graphRevision};
  const stage=(kind,nodeId,count,age,wait='NONE')=>({kind,nodeId,backlog:count==null?null:String(count),
    oldestWaitMillis:age==null?null:String(age),wait});
  const target=(item,count,age,latest)=>{
    const unknown=count&&!confirmed?1:0;
    return {...stage('TARGET','output',count,age,count?'EXTERNAL':'NONE'),
      targetId:item.targetId,bindingVersion:item.bindingVersion,
      receipts:latest?{confirmed:String(5000-count),pending:String(count-unknown),unknown:String(unknown)}:null};
  };
  const points=Array.from({length:11},(_,i)=>{
    const backlog=slow?0:i===6?320:12*i;
    return {observedAt:new Date(Date.parse(row.observedAt)-(10-i)*1000).toISOString(),stages:[
      stage('SOURCE','input',i%2,10*(i%2),i%2?'PLATFORM':'NONE'),
      stage('COMMIT','mean',backlog,slow?0:i*210,backlog?'PLATFORM':'NONE'),
      stage('TIMER','associate',2,500+i*100,'BUSINESS'),
      stage('PROJECTION','mean',0,0),
      target(a,0,0,i===10),target(b,slow?(i===10?pending:i*49):0,slow?i*120:0,i===10),
      stage('BACKUP','input',i===0?null:i*2,i===0?null:i*15,i?'PLATFORM':'MISSING')
    ]};
  });
  row.stageCurve={context,points};
  return row;
}
