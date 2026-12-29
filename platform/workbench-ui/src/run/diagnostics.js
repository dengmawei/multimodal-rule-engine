import {identity,revision} from '../preview/wire-values.js';
import {checkContinuity,continuityLimit} from './continuity.js';

export const causes = {
  MANAGED_INTERRUPTED:'受管计算已中断',
  MISSING:'缺少成员', PENDING:'等待发布', UNKNOWN:'回执待确认', FAILED:'执行失败',
  REJECTED:'目标拒绝', CONFLICT:'回执冲突',
  BACKPRESSURE:'阶段积压', UNCONFIRMED:'提交待核实', GAP:'恢复材料不足'
};
export const transfers = {ACTIVATE:'切换版本',ROLLBACK:'回退版本'};
export const actions = {PAUSE:'暂停规则', RESUME:'恢复规则', STOP:'停止规则',...transfers};

// 两个入口共用回退限制。查证提示不改变责任，只有后续权威观测可解除限制。
export function rollbackLimit(row){
  const transfer=row.transfer;
  if(!row.ROLLBACK||!transfer)return '';
  if(row.ROLLBACK.affected.length)return '逆向不兼容，禁止在线回退。';
  if(row.commit==='UNCONFIRMED'||row.frames?.some(f=>f.state==='UNCONFIRMED'))
    return '提交待核实，请查证原帧后重新评估。';
  const blocked=['UNKNOWN','CONFLICT','REJECTED'];
  const unresolved=item=>blocked.includes(item.state);
  if(blocked.includes(row.delivery)||row.deliveries?.some(unresolved)||transfer.deliveries?.some(unresolved)||
    transfer.segments.some(s=>s.deliveries.some(unresolved)))
    return '回退受限。请先查证原尝试，等待控制端确认回执。';
  if(!row.deliveries&&!transfer.deliveries)return '缺少当前交付记录，请重查版本。';
  if(transfer.segments.at(-1)?.version!==row.ROLLBACK.to)return '缺少上一次交接依据，禁止在线回退。';
  return '';
}

// 运行身份不随版本改变，目标由服务器按原控制修订选择。缺少差异报告时禁止确认。
export function transferPrior(row){
  if(!row?.transfer?.partitionReceipt)return;
  return {partitions:row.transfer.partitions.map(({stageId,partitionId,nextPosition})=>({stageId,partitionId,nextPosition}))};
}

export function transferable(row,action){
  if(row&&Object.hasOwn(row,'managedTransfer'))return false;
  const report=row?.[action];
  return row?.instance==='RUNNING'&&Array.isArray(row.actions)&&row.actions.includes(action)
    &&report?.from===(row.version??row.run?.version)&&!!report?.to&&report.from!==report.to
    &&(action!=='ACTIVATE'||report.to===(row.latestVersion??row.published?.version))
    &&Array.isArray(report.affected)&&!report.affected.length&&!!row.transfer
    &&!continuityLimit(row,action)
    &&row.commit!=='UNCONFIRMED'&&!row.frames?.some(f=>f.state==='UNCONFIRMED')
    &&(action!=='ROLLBACK'||!rollbackLimit(row))
    // 旧观测只支持单切点，必须由服务明确声明整组回执才开放多分区命令。
    &&(!row.transfer.partitions||row.transfer.partitions.length===1||row.transfer.partitionReceipt===true);
}
const partitionKey=p=>JSON.stringify([identity(p.stageId),identity(p.partitionId)]);
// 回执是接管进度下界。读副本滞后时不可把旧版、旧代次或任一分区的旧位置当作回退结果。
export function reachedCutover(row,cutover){
  if(!cutover)return true;
  if(!row||revision(row.controlRevision)<revision(cutover.revision)||
    revision(row.ownerEpoch)<=revision(cutover.ownerEpoch))return false;
  if(row.controlRevision===cutover.revision&&(row.version??row.run?.version)!==cutover.version)return false;
  const heads=new Map(row.transfer?.partitions?.map(p=>[partitionKey(p),p.nextPosition]));
  return heads.size===cutover.partitions.length&&cutover.partitions.every(p=>{
    const next=heads.get(partitionKey(p));
    return next!=null&&revision(next)>=revision(p.nextPosition);
  });
}
function checkProgress(parts,previous){
  unique(parts,partitionKey);
  requireValid(parts.length>0);
  const prior=new Map(previous?.map(p=>[partitionKey(p),p]));
  if(previous)requireValid(parts.length===prior.size);
  for(const p of parts){
    checkFrame(p);
    const start=revision(p.startPosition),next=revision(p.nextPosition);
    if(p.commitSeq==='0')requireValid(start===next&&p.lastPosition==null&&p.stateOnly==null);
    else if(p.timer===true)requireValid(start<=next&&p.lastPosition==null&&typeof p.stateOnly==='boolean');
    else requireValid(start<=revision(p.lastPosition)&&revision(p.lastPosition)<next&&typeof p.stateOnly==='boolean');
    if(p.acceptedNextPosition!=null)requireValid(revision(p.acceptedNextPosition)>=next);
    const old=prior.get(partitionKey(p));
    if(previous)requireValid(old&&next>=revision(old.nextPosition));
  }
}
function checkResponsibilities(items){
  unique(items,d=>identity(d.effectId));
  for(const item of items){
    checkDelivery(item);
    requireValid(['PENDING','UNKNOWN','ACKNOWLEDGED','CONFLICT','REJECTED'].includes(item.state));
  }
}
export function checkTransfer(row,previous){
  for(const action of Object.keys(transfers)){
    const report=row[action];
    if(!report)continue;
    requireValid(identity(report.from)===(row.version??row.run?.version)&&identity(report.to)!==report.from);
    if(action==='ACTIVATE')requireValid(report.to===(row.latestVersion??row.published?.version));
    requireValid(Array.isArray(report.affected)&&Array.isArray(report.differences)
      &&report.differences.every(v=>typeof v==='string'));
    report.affected.forEach(identity);
    checkContinuity(row,report);
  }
  if(!row.transfer)return;
  const {partitions,segments,deliveries,commitSeq,nextPosition}=row.transfer;
  if(row.transfer.partitionReceipt===true)requireValid(Array.isArray(partitions));
  if(deliveries!=null)checkResponsibilities(deliveries);
  if(partitions!=null)checkProgress(partitions,previous?.transfer?.partitions);
  else requireValid(!previous?.transfer?.partitions);
  if(!partitions||partitions.length===1){
    revision(commitSeq);
    revision(nextPosition);
    if(partitions)requireValid(partitions[0].nextPosition===nextPosition&&partitions[0].commitSeq===commitSeq);
    if(previous?.transfer?.nextPosition!=null)requireValid(revision(nextPosition)>=revision(previous.transfer.nextPosition));
  }
  requireValid(Array.isArray(segments));
  // 每个阶段的逻辑分区独立核对，不能把另一分区的较大位点当成本分区的进度。
  const heads=new Map(partitions?.map(p=>[partitionKey(p),p]));
  const sealed=new Map();
  for(const segment of segments){
    identity(segment.version);
    const key=partsKey(segment);
    const old=sealed.get(key);
    requireValid(revision(segment.epoch)>(old?.epoch??0n)&&revision(segment.epoch)<revision(row.ownerEpoch));
    revision(segment.commitSeq);
    const cut=revision(segment.nextPosition);
    const head=heads.get(key);
    requireValid(cut>=(old?.cut??0n)&&cut<=revision(head?head.startPosition:nextPosition));
    sealed.set(key,{epoch:revision(segment.epoch),cut,version:segment.version});
    checkResponsibilities(segment.deliveries);
  }
  // 已交接的每个分区都要有同一来源版本的封存记录，缺失时不能展示可接续结论。
  if(segments.length){
    for(const [key,head] of heads){
      const predecessor=sealed.get(key);
      requireValid(predecessor?.cut===revision(head.startPosition)&&predecessor.version===segments.at(-1).version);
    }
  }
  function partsKey(segment){
    if(!partitions)return '';
    if(partitions.length===1&&!segment.stageId&&!segment.partitionId)return partitionKey(partitions[0]);
    const key=partitionKey(segment);
    requireValid(heads.has(key));
    return key;
  }
}
const labels = {
  INTERRUPTED:'计算已中断',
  STALE:'观测过期', UNOBSERVED:'未观测', BLOCKED:'已阻断', RUNNING:'运行中', PAUSED:'已暂停', STOPPED:'已停止', FAILED:'执行失败', READY:'就绪',
  VALID:'有效', EXPIRED:'到期', RECOVERED:'已恢复', MISSING:'缺少成员', WAITING:'等待中',
  INVALIDATED:'明确失效', WAITING_PERIOD:'等待周期',
  GAP:'材料不足', COMMITTED:'已提交', NOT_COMMITTED:'未提交', UNCONFIRMED:'待核实', PENDING:'等待发布',
  REJECTED:'目标拒绝', CONFLICT:'回执冲突', NONE:'暂无记录',
  ACKNOWLEDGED:'已确认', BACKPRESSURE:'积压', NORMAL:'正常'
};
export function label(value) {
  return Object.hasOwn(labels,value) ? labels[value] : '未知';
}
export const deliveryLabel = value => value==='UNKNOWN' ? '回执待确认' : label(value);
export const causeLabel = row => Object.hasOwn(causes,row.cause) ? causes[row.cause] :
  row.cause==='NONE' ? '无异常报告' : '原因未知';
export const keyOf = row => JSON.stringify([row.operationId,row.groupId]);
export const attention = (row,seconds) => Number.isFinite(seconds) && seconds>0 &&
  row.waitMillis!=null && BigInt(row.waitMillis)>=BigInt(Math.ceil(seconds*1000));

function requireValid(condition) {
  if (!condition) throw new Error('INVALID_OBSERVATION');
}
function unique(rows,key) {
  requireValid(Array.isArray(rows) && new Set(rows.map(key)).size===rows.length);
}
function checkFrame(frame) {
  identity(frame.stageId);
  identity(frame.partitionId);
  revision(frame.commitSeq);
  revision(frame.nextPosition);
  requireValid(typeof frame.frameDigest==='string' && /^sha256:[a-f0-9]{64}$/.test(frame.frameDigest));
}
function checkDelivery(item) {
  for (const field of ['outputId','effectId','targetId','bindingVersion']) identity(item[field]);
  if (item.attemptId!=null) identity(item.attemptId);
  if (item.waitMillis!=null) revision(item.waitMillis);
  requireValid(typeof item.payloadDigest==='string' && /^sha256:[a-f0-9]{64}$/.test(item.payloadDigest));
  if (item.state==='ACKNOWLEDGED') identity(item.receiptId);
}
function checkSample(row) {
  requireValid(Number.isFinite(Date.parse(row.observedAt)));
  for (const key of ['instance','calculation','commit','delivery','cause']) requireValid(typeof row[key]==='string');
  if (row.waitMillis!=null) revision(row.waitMillis);
  if (row.deliveryBacklog!=null) revision(row.deliveryBacklog);
  unique(row.nodes,n=>identity(n.nodeId));
  for (const node of row.nodes) {
    if (node.reading!=null) {
      requireValid(typeof node.reading.value==='string' && /^-?\d+(\.\d+)?$/.test(node.reading.value));
      requireValid(typeof node.reading.unit==='string' && node.reading.unit.trim());
    }
    if (node.nextDueAt!=null) {
      requireValid(typeof node.nextDueAt==='string' && Number.isFinite(Date.parse(node.nextDueAt)));
    }
  }
  const nodes = new Set(row.nodes.map(n=>n.nodeId));
  if (row.nodeId!=null) requireValid(nodes.has(row.nodeId));
  unique(row.edges,e=>identity(e.edgeId));
  for (const edge of row.edges) {
    for (const end of [edge.from,edge.to]) {
      requireValid(nodes.has(end.nodeId));
      identity(end.portId);
    }
  }
  unique(row.members,m=>identity(m.assetId));
  if (row.expectedMembers!=null) {
    requireValid(Number.isSafeInteger(row.expectedMembers) && row.expectedMembers>0 &&
      row.members.length<=row.expectedMembers);
  }
  for (const member of row.members) {
    if (member.invalidReason!=null) {
      requireValid(member.state==='INVALIDATED');
      identity(member.invalidReason);
    }
    if (member.cause!=null) {
      requireValid(!!member.invalidReason);
      identity(member.cause.assetId);
      identity(member.cause.businessPointId);
    }
  }
  unique(row.deliveries,d=>identity(d.effectId));
  row.deliveries.forEach(checkDelivery);
  for (const list of [row.queues,row.recovery]) {
    unique(list,r=>JSON.stringify([identity(r.stageId),identity(r.partitionId)]));
  }
  unique(row.sources,s=>JSON.stringify([identity(s.sourceInstance),s.sourcePartition]));
  unique(row.frames,frameKey);
  row.frames.forEach(checkFrame);
}
export function checkProjection(space,data,previous) {
  requireValid(data.spaceId===space && Number.isFinite(Date.parse(data.observedAt)));
  const seq = revision(data.sequence);
  if (previous) {
    requireValid(seq>revision(previous.sequence) && Date.parse(data.observedAt)>=Date.parse(previous.observedAt));
  }
  unique(data.items,keyOf);
  for (const row of data.items) {
    for (const id of [row.operationId,row.groupId,row.graphId,row.runScope,row.version]) identity(id);
    if (row.latestVersion!=null) identity(row.latestVersion);
    requireValid(typeof row.observedAt==='string');
    if (row.eventId!=null) identity(row.eventId);
    if (row.eventExpired!=null) requireValid(typeof row.eventExpired==='boolean');
    revision(row.ownerEpoch);
    revision(row.controlRevision);
    requireValid(Array.isArray(row.actions) && Array.isArray(row.changes) && row.changes.every(c=>typeof c==='string'));
    if(row.cause==='MANAGED_INTERRUPTED'||row.managedRevision!=null){
      // 受管修订与父级命令修订独立。中断行不得携带旧帧、旧曲线或继续计算的动作。
      requireValid(row.cause==='MANAGED_INTERRUPTED'&&row.calculation==='INTERRUPTED'&&
        revision(row.managedRevision)>0n&&row.actions.every(a=>a==='STOP')&&
        !row.eventExpired&&!row.history.length&&!row.frames.length&&!row.stageCurve);
    }
    const old=previous?.items.find(item=>keyOf(item)===keyOf(row));
    if(old?.runScope===row.runScope&&Object.hasOwn(old,'managedTransfer'))
      requireValid(Object.hasOwn(row,'managedTransfer'));
    checkTransfer(row,old?.runScope===row.runScope?old:null);
    checkSample(row);
    requireValid(Date.parse(row.observedAt)<=Date.parse(data.observedAt));
    unique(row.history,s=>s.observedAt);
    for (const sample of row.history) {
      checkSample(sample);
      requireValid(Number.isSafeInteger(sample.elapsedMillis) && sample.elapsedMillis>=0 &&
        Date.parse(sample.observedAt)<=Date.parse(row.observedAt));
      for (const field of [...scopeKeys,'graphId']) {
        if (Object.hasOwn(sample,field)) requireValid(sample[field]===row[field]);
      }
    }
    if (old?.runScope===row.runScope) {
      requireValid(Date.parse(row.observedAt)>=Date.parse(old.observedAt) &&
        revision(row.ownerEpoch)>=revision(old.ownerEpoch) &&
        revision(row.controlRevision)>=revision(old.controlRevision));
    }
  }
  return data;
}

// 原帧和目标回执只读查证。代次、冻结版本和业务身份必须同时匹配，不能按机组或目标名猜测。
export const frameKey = f=>JSON.stringify([f.stageId,f.partitionId,f.commitSeq]);
const scopeKeys=['operationId','runScope','version','ownerEpoch','groupId'];
const pick=(row,keys)=>Object.fromEntries(keys.map(k=>[k,row[k]]));
const matches=(actual,expected)=>Object.entries(expected).every(([k,v])=>actual?.[k]===v);
const checks={
  frames:['stageId','partitionId','commitSeq','nextPosition','frameDigest'],
  deliveries:['outputId','effectId','targetId','bindingVersion','attemptId','payloadDigest']
};
export const evidenceKey=(row,kind,item)=>JSON.stringify([pick(row,scopeKeys),row.graphId,row.eventId,
  kind,pick(item,checks[kind]),item.state]);
export class RunApi {
  constructor(client,space) {
    this.client=client;
    this.space=identity(space);
    this.base='/api/control/spaces/'+space+'/runs';
  }
  snapshot(signal) {
    return this.client.call(this.base,'GET',null,signal,{timeoutMillis:8000});
  }
  async inspect(row,kind,item,signal) {
    // 未决责任只能按原尝试查证。缺少标识时禁止退化成按目标或效果查询。
    if (kind==='deliveries') {
      requireValid(item.state==='UNKNOWN' && item.attemptId!=null);
      checkDelivery(item);
    } else {
      requireValid(kind==='frames');
      checkFrame(item);
    }
    for (const field of ['runScope','version','groupId']) identity(row[field]);
    revision(row.ownerEpoch);
    const expected={spaceId:this.space,...pick(row,scopeKeys),...pick(item,checks[kind])};
    const params=new URLSearchParams(Object.entries(expected).filter(([,v])=>v!=null));
    const result=await this.client.call(this.base+'/'+identity(row.operationId)+'/'+kind+'?'+params,'GET',null,signal);
    requireValid(matches(result,expected));
    if (kind==='frames' && result.state==='COMMITTED') return '原帧已提交';
    if (kind==='frames' && result.state==='NOT_COMMITTED') return '原帧未提交';
    if (kind==='deliveries' && result.state==='ACKNOWLEDGED') return '已确认回执 '+identity(result.receiptId);
    return '仍待核实';
  }
  // 命令作用于整个规则实例。确认后只按原请求 GET，网络失败或竞争结果不明时不生成第二次写入。
  async command(intent,verify,destination,prior=null) {
    const graphCommand=['PUBLISH','START'].includes(intent.action);
    const path=graphCommand ? '/api/control/spaces/'+this.space+'/point-rules/'+identity(intent.graphId)+'/commands'
      : this.base+'/'+identity(intent.operationId)+'/commands';
    try {
      const receipt=await (verify ? this.client.call(path+'/'+identity(intent.requestId)) :
        this.client.call(path,'POST',intent,undefined,{timeoutMillis:85000}));
      if (!matches(receipt,intent)) return null;
      if (receipt.phase==='REJECTED' && (!receipt.reason || receipt.revision!=null ||
          receipt.effectiveOperation!=null || receipt.instance!=null)) return null;
      // 正式回执必须推进且只推进一次控制修订。发布不能改变实例或接管旧运行。
      if (receipt.phase==='CONFIRMED') {
        if (revision(receipt.revision)!==revision(intent.controlRevision)+1n) return null;
        if (intent.action==='PUBLISH') {
          if (!prior || receipt.instance!==prior.instance ||
              (receipt.effectiveOperation??null)!==prior.operationId) return null;
        } else if (intent.action==='START') {
          if (receipt.instance!=='RUNNING'||!identity(receipt.effectiveOperation)) return null;
        } else {
          const expected={PAUSE:'PAUSED',STOP:'STOPPED',RESUME:'RUNNING',ACTIVATE:'RUNNING',ROLLBACK:'RUNNING'};
          if (receipt.instance!==expected[intent.action]||receipt.effectiveOperation!==intent.operationId) return null;
        }
      }
      if (Object.hasOwn(transfers,intent.action) && receipt.phase==='CONFIRMED') {
        if(identity(receipt.effectiveVersion)===intent.version||
          (destination&&receipt.effectiveVersion!==destination))return null;
        if(prior?.partitions || receipt.partitions){
          const cuts=receipt.partitions;
          requireValid(Array.isArray(cuts)&&cuts.length>0&&cuts.length===prior?.partitions?.length);
          unique(cuts,partitionKey);
          const expected=new Map(prior.partitions.map(p=>[partitionKey(p),p]));
          for(const cut of cuts){
            const old=expected.get(partitionKey(cut));
            requireValid(old&&revision(cut.nextPosition)>=revision(old.nextPosition)
              &&/^sha256:[0-9a-f]{64}$/.test(cut.frameDigest));
          }
          return {requestId:intent.requestId,phase:receipt.phase,
            cutover:{revision:receipt.revision,version:receipt.effectiveVersion,ownerEpoch:intent.ownerEpoch,
              partitions:cuts.map(p=>pick(p,['stageId','partitionId','nextPosition']))},
            message:'已确认交接到 '+receipt.effectiveVersion+'，共 '+cuts.length+' 个分区。请核对最新提交头。'};
        }
        revision(receipt.nextPosition);
        return {requestId:intent.requestId,phase:receipt.phase,
          message:'已确认交接到 '+receipt.effectiveVersion+'，接续位置 '+receipt.nextPosition+'。当前状态请看最新观测。'};
      }
      if(receipt.phase==='REJECTED'&&receipt.reason==='WAITING_CAPACITY'){
        return {requestId:intent.requestId,phase:'REJECTED',
          message:'执行资源未就绪，本次操作已拒绝。请结束核对，待有空位后手动重试。'};
      }
      const reason=receipt.reason && /^[A-Z0-9_]+$/.test(receipt.reason) ? ' · '+receipt.reason : '';
      return {requestId:intent.requestId,phase:receipt.phase,
        message:receipt.phase==='REJECTED'?'操作被拒绝，请重新核对权限和运行状态。'+reason:
          intent.action==='PUBLISH'?'发布已确认，未自动启动。':'操作已确认，实例状态以最新观测为准。'};
    } catch (error) {
      // 网关故障可能包含上游的错误码。只有提交时明确的拒绝可结束等待。
      if (!verify && ([401,403].includes(error?.status) ||
          (error?.status===409 && error.code==='CONTROL_REVISION_CONFLICT'))) {
        return {requestId:intent.requestId,phase:'REJECTED',message:'权限或运行版本已变更，请重新查询。'};
      }
      return null;
    }
  }
}

export function intentFor(row,action,requestId) {
  requireValid(!Object.hasOwn(row,'managedTransfer'));
  requireValid(Object.hasOwn(actions,action) && row.actions.includes(action));
  return Object.freeze({...pick(row,['operationId','runScope','version','ownerEpoch','controlRevision']),
    action,requestId:identity(requestId)});
}
export function permits(row,intent) {
  return !!row && !Object.hasOwn(row,'managedTransfer') && row.actions.includes(intent.action) &&
    (!Object.hasOwn(transfers,intent.action)||transferable(row,intent.action)) && matches(row,
    pick(intent,['operationId','runScope','version','ownerEpoch','controlRevision']));
}
