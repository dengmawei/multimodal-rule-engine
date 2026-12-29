import {identity,revision} from '../preview/wire-values.js';
import {checkContext,checkTarget,readImpact,readObservation} from '../shared/window-evidence.js';

const signals={
  MISSING_EVIDENCE:'缺少依据', WAITING:'业务等待', NOT_COMMITTED:'计算未提交', COMMIT_UNKNOWN:'提交待查证',
  DELIVERY_UNKNOWN:'外发回执未知', SOURCE_LAG:'来源待接管', COMPUTE_LAG:'计算队列积压', TIMER_DUE:'定时动作到期',
  PROJECTION_LAG:'投影落后', UNSCANNED:'交付责任待扫描', DELIVERY_LAG:'目标待确认', BACKUP_LAG:'备份待核对'
};
function check(ok) {
  if (!ok) throw new Error('INVALID_STAGE_PROGRESS');
}
function count(value) {
  check(Number.isSafeInteger(value)&&value>=0);
  return BigInt(value);
}
const optional=value=>value==null?null:count(value);
const contextKey=c=>JSON.stringify([c.graph.spaceId,c.graph.graphId,c.graph.graphRevision,c.runId,c.objectId,
  c.sourceId,c.nodeId,c.eventId,c.startMillis,c.endMillis,c.observedAtMillis]);

// 概况只使用登记宿主给出的各段口径。定时器计到期动作，投影差额计同分区提交帧，最老等待不能由墙钟推算。
function sample(group,entry) {
  const {window:w,source,compute,timers,projection,targets,backup}=entry.progress;
  const c=w.context;
  const values=new Map();
  function add(key,title,lag,unit='条',wait=null,receipts=null) {
    check(!values.has(key));
    group.lanes.set(key,{key,title,unit,nodeId:c.nodeId});
    const items=lag==null?null:count(lag.items);
    const age=optional(lag?.oldestMillis);
    values.set(key,{count:items,age,receipts,wait:wait??(items==null?'未观测':items?'平台延迟':'无积压')});
  }
  if (source) {
    check(source.spaceId===c.graph.spaceId && source.instanceId===c.sourceId && Array.isArray(source.lanes));
    for (const l of source.lanes) {identity(l.deviceId);count(l.next);count(l.partition);}
  }
  add('source','来源接管',source?.lag);
  add('compute','计算提交',compute.queue,'条',compute.unresolved!=null?'提交待查证':null);
  if (timers) check(count(timers.due)<=count(timers.pending));
  add('timers','到期动作',timers&&{items:timers.due},'项',
    timers?.pending&&!timers.due?'尚未到期':null);
  const head=count(compute.committed);
  // 提交头不能换算为处理耗时。保留服务给出的纳秒值，缺测与实测零分开。
  const computeNanos=optional(compute.computeNanos);
  const commitNanos=optional(compute.commitNanos);
  if (compute.unresolved!=null) check(count(compute.unresolved)===head+1n);
  if (projection) {
    for (const n of [projection.applied,projection.checkpoint,projection.scanned]) {
      if (n!=null) check(count(n)<=head);
    }
  }
  add('projection','投影落后',projection?.applied==null?null:{items:compute.committed-projection.applied},'帧');
  if (!targets.length) add('targets','目标交付',null,'笔');
  for (const t of targets) {
    const name=identity(t.targetId);
    revision(t.bindingRevision);
    const total=count(t.backlog.items),flight=count(t.inFlight),unknown=count(t.unknown);
    check(unknown<=flight&&flight<=total);
    add(JSON.stringify([name,t.bindingRevision]),'目标 '+name+' · 绑定 '+t.bindingRevision,t.backlog,'笔',
      unknown?'回执待确认':total?'待确认':'无积压',
      {confirmed:count(t.confirmed),pending:total-flight,inFlight:flight,unknown});
  }
  if (backup) {
    const {query,observedAt,committedAt}=backup.observation;
    check(query.spaceId===c.graph.spaceId&&query.sourceInstanceId===c.sourceId&&count(observedAt)<=c.observedAtMillis);
    if(committedAt!=null)check(count(committedAt)<=observedAt);
  }
  add('backup','原始备份',backup?.lag,'条',({RETRYING:'重试中',CONFLICT:'冲突',DISABLED:'未启用'})[backup?.observation.state]);
  const reasons=entry.signals.map(code=>{
    check(Object.hasOwn(signals,code));
    return signals[code];
  });
  return {entry,values,reasons,computeNanos,commitNanos,
    observedAt:new Date(c.observedAtMillis).toISOString(),label:c.observedAtMillis/1000+' 秒'};
}

// 分页游标是登记次序。乱序补录按观察时刻定位，绝不将不同对象、分支、分区、版本或持有代次拼在一起。
export async function readStages(api,run,signal,fromAlert=false) {
  const pin=fromAlert?readImpact(await api.client.call(api.base+'/alerts','GET',null,signal),api.space).context:null;
  const id=identity(pin?.runId??run);
  const groups=new Map();
  let after='0',truncated=false,more=true;
  for (let page=0;more&&page<8;page++) {
    const data=await api.client.call(api.base+'/'+id+'/progress?after='+after+'&limit=16','GET',null,signal);
    check(Array.isArray(data.items)&&data.items.length<=16&&typeof data.hasMore==='boolean'&&typeof data.truncated==='boolean');
    for (const entry of data.items) {
      check(revision(entry.sequence)>revision(after));
      after=entry.sequence;
      const {window:w,compute}=entry.progress;
      const c=w.context;
      checkContext(c);
      check(c.graph.spaceId===api.space&&compute.spaceId===api.space&&c.runId===id&&compute.runId===id);
      check(['TIMELY','COMPLETE'].includes(w.branch)&&['FINAL','WAITING','MISSING','EXPIRED'].includes(w.state)
        &&['COMMITTED','NOT_COMMITTED','NOT_OBSERVED'].includes(w.computation));
      check((w.branch==='TIMELY')===(w.cutoffMillis!=null));
      if (w.cutoffMillis!=null) check(count(w.cutoffMillis)>=c.endMillis);
      if (w.trustedThroughMillis!=null) count(w.trustedThroughMillis);
      check(w.computation!=='COMMITTED'||w.state==='FINAL');
      check(Array.isArray(w.attempts)&&(!w.attempts.length||w.computation==='COMMITTED'));
      const bindings=new Set();
      for (const a of w.attempts) {
        checkTarget(a);
        const key=JSON.stringify([a.original.targetId,a.original.bindingRevision]);
        check(a.original.runId===id&&a.original.spaceId===api.space&&!bindings.has(key)
          &&(a.confirmedAtMillis==null||a.confirmedAtMillis<=c.observedAtMillis));
        bindings.add(key);
      }
      const key=JSON.stringify([c.graph.graphId,c.graph.graphRevision,c.sourceId,c.objectId,c.nodeId,w.branch,
        identity(compute.version),identity(compute.stageId),identity(compute.partitionId),revision(compute.ownerEpoch).toString()]);
      if (!groups.has(key)) groups.set(key,{key,lanes:new Map(),samples:[]});
      const group=groups.get(key);
      group.samples.push(sample(group,entry));
    }
    check(data.nextAfter===after&&(!data.hasMore||data.items.length===16));
    truncated ||= data.truncated;
    more=data.hasMore;
  }
  const curves=[...groups.values()];
  for (const curve of curves) {
    // 已知绑定时，历史空列表在各绑定处留空，避免再显示一行没有测量依据的目标合计。
    const lanes=[...curve.lanes.values()];
    if (lanes.some(l=>l.unit==='笔'&&l.key!=='targets')) curve.lanes.delete('targets');
    const backup=curve.lanes.get('backup');
    curve.lanes.delete('backup');
    curve.lanes=[...curve.lanes.values(),backup];
    curve.samples.sort((a,b)=>a.observedAt.localeCompare(b.observedAt));
  }
  const matches=pin?curves.flatMap(g=>g.samples.filter(s=>contextKey(s.entry.progress.window.context)===contextKey(pin))):[];
  if (pin&&matches.length!==1) throw new Error('AMBIGUOUS_STAGE');
  return {id,curves,truncated,more,pin:matches[0]};
}

export async function readOriginal(api,w,signal) {
  const c=w.context;
  const path=api.base+'/'+c.runId+'/events/'+c.eventId+'/windows/'+c.startMillis+'/'+w.branch+'/at/'+c.observedAtMillis;
  const frame=readObservation(await api.client.call(path,'GET',null,signal),c);
  check(frame.branch===w.branch&&frame.computation===w.computation&&frame.result.state===w.state
    &&frame.cutoffMillis===w.cutoffMillis&&frame.trustedThroughMillis===w.trustedThroughMillis
    &&frame.targets.length===w.attempts.length);
  for (const [i,a] of w.attempts.entries()) {
    const t=frame.targets[i];
    check(Object.keys(a.original).every(k=>a.original[k]===t.original[k])&&a.receipt===t.receipt
      &&a.sendCount===t.sendCount&&a.confirmedAtMillis===t.confirmedAtMillis&&a.allowedAction===t.allowedAction);
  }
  return frame;
}
