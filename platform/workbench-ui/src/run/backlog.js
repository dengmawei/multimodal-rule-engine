import {identity,revision} from '../preview/wire-values.js';

const kinds={SOURCE:'来源接管',COMMIT:'计算提交',TIMER:'定时触发',PROJECTION:'点投影',
  TARGET:'目标',BACKUP:'原始备份'};
const waits={MISSING:'缺少依据',BUSINESS:'业务等待',PLATFORM:'平台延迟',EXTERNAL:'外部等待',
  UNKNOWN:'回执待确认',NONE:'无等待'};
const contextFields=['operationId','graphId','runScope','version','ownerEpoch','groupId','eventId','graphRevision'];
const requireValid=ok=>{if (!ok) throw new Error('INVALID_CURVE');};
export const formatCount=value=>value==null?'未提供':value.toLocaleString('zh-CN');

export function peakIndex(points) {
  let peak=-1;
  points.forEach(({count},i)=>{
    if (count!=null && (peak<0||count>points[peak].count)) peak=i;
  });
  return peak;
}

// 分段观测是当前运行投影的可选扩展。只读授权响应内的同版事件，不把队首数、位点或等待时长换算为积压。
export function stageCurve(space,row) {
  if (row.stageCurve==null) return null;
  try {
    const {context,points}=row.stageCurve;
    requireValid(context.spaceId===space && contextFields.every(k=>context[k]===row[k]));
    identity(row.eventId);
    requireValid(Array.isArray(points)&&points.length>0&&points.length<=120);
    const nodes=new Set(row.nodes.map(n=>n.nodeId));
    const lanes=new Map();
    let previous=-1;
    const samples=points.map(({observedAt,stages})=>{
      const time=Date.parse(observedAt);
      requireValid(typeof observedAt==='string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{1,9})?Z$/.test(observedAt)
        && time>previous && time<=Date.parse(row.observedAt));
      previous=time;
      requireValid(Array.isArray(stages)&&stages.length<=128);
      const values=new Map();
      for (const stage of stages) {
        const {kind,nodeId,targetId,bindingVersion,backlog,oldestWaitMillis,wait}=stage;
        requireValid(Object.hasOwn(kinds,kind)&&nodes.has(nodeId)&&Object.hasOwn(waits,wait));
        const target=kind==='TARGET';
        if (target) {
          identity(targetId);
          identity(bindingVersion);
        } else requireValid(targetId==null&&bindingVersion==null);

        const key=JSON.stringify([kind,nodeId,targetId,bindingVersion]);
        requireValid(!values.has(key));
        lanes.set(key,{key,nodeId,title:target?'目标 '+targetId+' · 绑定 '+bindingVersion:kinds[kind]});
        const count=backlog==null?null:revision(backlog);
        const age=oldestWaitMillis==null?null:revision(oldestWaitMillis);
        requireValid(count!==0n || age==null || age===0n);
        let receipts=null;
        if (stage.receipts!=null) {
          requireValid(target);
          const {confirmed,pending,unknown}=stage.receipts;
          receipts={confirmed:revision(confirmed),pending:revision(pending),unknown:revision(unknown)};
          // 未知回执是待结清责任的一部分。缺失总数时不以可见明细反推总数。
          requireValid(count==null || receipts.pending+receipts.unknown<=count);
        }
        values.set(key,{count,age,wait:waits[wait],receipts});
      }
      return {observedAt,values};
    });
    requireValid(lanes.size>0 && lanes.size<=128);
    return {key:JSON.stringify(contextFields.map(k=>row[k])),samples,lanes:[...lanes.values()]};
  } catch {
    // 局部数据损坏不应影响其他运行或授权状态的刷新。
    return {invalid:true};
  }
}

// 仅用于同一起点、逐条提交、A/B 连续确认的双端历史轮。多输出和按变化发布不能套用此公式。
function split({source,committed,A,B}) {
  const received=revision(source),done=revision(committed),a=revision(A),b=revision(B);
  requireValid(received>=done && done>=a && done>=b);
  const both=a<b?a:b;
  return {count:received-both,before:received-done,after:done-both,received,done,a,b};
}

export function commitArchive(space,archive) {
  if (archive==null) return null;
  try {
    const {minutes,deadline,archiveId}=archive;
    requireValid(archive.spaceId===space && archive.protocol==='DUAL_PREFIX_HOUR' &&
      Array.isArray(minutes)&&minutes.length===60);
    let previous;
    function ordered(sample) {
      const current=split(sample);
      if (previous) requireValid(['received','done','a','b'].every(k=>current[k]>=previous[k]));
      previous=current;
      return current;
    }
    const points=minutes.map((sample,i)=>{
      const us=revision(sample.timeUs);
      requireValid(us/60000000n===BigInt(i));
      const label=i+' 分 '+Number(us%60000000n)/1000000+' 秒';
      return {...ordered(sample),label};
    });
    const exact=ordered(deadline);
    const planned=revision(deadline.planned);
    requireValid(planned>=exact.received);
    return {archiveId:identity(archiveId),points,exact:{...exact,sourceGap:planned-exact.received}};
  } catch {
    return {invalid:true};
  }
}
