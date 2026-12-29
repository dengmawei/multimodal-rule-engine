import {exactFields,identity,revision} from '../preview/wire-values.js';

export const responsibilities={ALARM:'未恢复告警',WINDOW:'未结窗口',TIMER:'待触发定时动作',DELIVERY:'未决交付'};
export const migrationModes={MOVE:'按计划迁移完整分区',TAKEOVER:'故障接管完整分区',RETAIN:'保留原执行者',
  REPARTITION:'变更逻辑分区数量'};
const key=p=>JSON.stringify([identity(p.stageId),identity(p.partitionId)]);
const requireValid=ok=>{if(!ok)throw new Error('INVALID_CONTINUITY');};

// 决定属于当前控制修订和切换方向。不能把正向兼容判断、其他分区的进度用于回退。
export function checkContinuity(row,report){
  if(!Object.hasOwn(report,'continuity'))return;
  const value=report.continuity;
  exactFields(value,['controlRevision','ownerEpoch','mode','calendar','pending','partitions','approved']);
  requireValid(value.controlRevision===row.controlRevision&&value.ownerEpoch===row.ownerEpoch&&
    Object.hasOwn(migrationModes,identity(value.mode))&&typeof value.approved==='boolean');
  if(value.calendar!==null){
    const calendar=value.calendar;
    exactFields(calendar,['branch','from','to','commonBoundary']);
    identity(calendar.branch);
    identity(calendar.from);
    identity(calendar.to);
    const boundary=calendar.commonBoundary;
    requireValid(boundary===null||(typeof boundary==='string'&&
      /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:Z|[+-]\d\d:\d\d)$/.test(boundary)&&Number.isFinite(Date.parse(boundary))));
  }
  requireValid(Array.isArray(value.pending));
  for(const item of value.pending){
    exactFields(item,['kind','version','nodeId','reference']);
    requireValid(Object.hasOwn(responsibilities,identity(item.kind)));
    identity(item.version);
    identity(item.nodeId);
    identity(item.reference);
  }
  const heads=row.transfer?.partitions;
  requireValid(Array.isArray(heads)&&heads.length&&Array.isArray(value.partitions)&&
    value.partitions.length===heads.length);
  const remaining=new Map(heads.map(p=>[key(p),p]));
  for(const part of value.partitions){
    const head=remaining.get(key(part));
    requireValid(head&&head.nextPosition===part.nextPosition);
    revision(part.nextPosition);
    identity(part.fromWorker);
    identity(part.toWorker);
    if(value.mode==='RETAIN')requireValid(part.fromWorker===part.toWorker);
    remaining.delete(key(part));
  }
}

// 发布只冻结候选。未结责任仍属原版，换权始终需要单独的控制端许可。
export function continuityLimit(row,action){
  const value=row[action]?.continuity;
  if(!value)return row.releaseReview?'缺少本次接管依据，请重查版本。':'';
  if(value.mode==='REPARTITION')return '须先受控停写并验证状态转换，再由新版本接续。';
  if(value.calendar?.commonBoundary===null)return '日历没有共同边界，禁止在线切换。已运行班次按原版结算。';
  if(value.pending.some(item=>item.kind==='ALARM'))
    return '旧版继续负责至告警自然恢复。紧急撤权保留未决状态，不生成恢复事件。';
  if(value.pending.length)return '请先核对旧版未决责任，待控制端确认后重查。';
  if(!value.approved)return '尚未获准接管，请等待运维核准完整分区与写权。';
  return '';
}
