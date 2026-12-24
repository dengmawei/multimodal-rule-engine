import {exactFields,identity,revision} from '../preview/wire-values.js';
import {check,checkEdges} from '../graph/outputs/point-dependencies.js';

export const sources={DIRECT:'设备直报',RESERVED:'来源已预留',BOUND:'规则计算',UNBOUND:'未绑定'};
export const modes={RESIDENT:'常驻',FIRST:'首次',RESTORED:'恢复'};
export const states={CURRENT:'已追平',WAITING:'等待确认',GAP:'缺口暂停',RETENTION:'超出保留范围'};
const same=(a,b)=>a.assetId===b.assetId&&a.businessPointId===b.businessPointId;
const count=n=>Number.isInteger(n)&&n>=0&&n<=1000;

export function pointDetail(row,space,key,directoryRevision){
  exactFields(row,['spaceId','point','directoryRevision','source','upstream','downstream','restricted',
    'bindingRevision','activity']);
  check(row.spaceId===space&&same(row.point,key)&&row.directoryRevision===directoryRevision&&
    Object.hasOwn(sources,row.source)&&typeof row.restricted==='boolean');
  revision(row.directoryRevision);
  checkEdges(row.upstream);
  checkEdges(row.downstream);
  if(row.restricted)check(!row.upstream.length&&!row.downstream.length&&row.activity===null);
  if(row.source==='UNBOUND')check(row.bindingRevision===null);
  else revision(row.bindingRevision);
  if(!row.restricted&&['RESERVED','BOUND'].includes(row.source))
    check(row.upstream.some(e=>same(e.to,key)&&e.phase===row.source&&e.bindingRevision===row.bindingRevision));
  const a=row.activity;
  if(a===null)return row;
  exactFields(a,['bindingRevision','epoch','sequence','observedAt','position','eventId','sampleTime','value',
    'invalidReason','cause','subscriptions']);
  check(['BOUND','DIRECT'].includes(row.source)&&a.bindingRevision===row.bindingRevision);
  for(const field of ['epoch','sequence','position'])check(revision(a[field])>0n);
  identity(a.eventId);
  for(const field of ['observedAt','sampleTime'])check(typeof a[field]==='string'&&Number.isFinite(Date.parse(a[field])));
  if(a.invalidReason===null)check(typeof a.value==='string'&&a.cause===null);
  else{
    identity(a.invalidReason);
    check(a.value===null);
    if(a.cause)check(row.upstream.some(e=>same(e.from,a.cause)&&e.phase==='BOUND'));
  }
  check(Array.isArray(a.subscriptions)&&a.subscriptions.length<=256);
  const ids=new Set();
  for(const s of a.subscriptions){
    exactFields(s,['id','mode','startAfter','confirmed','verifiedThrough','state','count','recovered','invalidations']);
    check(!ids.has(identity(s.id))&&Object.hasOwn(modes,s.mode)&&Object.hasOwn(states,s.state));
    ids.add(s.id);
    const start=revision(s.startAfter),verified=revision(s.verifiedThrough),confirmed=revision(s.confirmed);
    check(start<=verified&&verified<=confirmed&&confirmed<=revision(a.position));
    check(s.state!=='CURRENT'||verified===revision(a.position));
    check(count(s.count)&&count(s.recovered)&&count(s.invalidations)&&s.recovered<=s.count&&
      (s.mode==='RESTORED'||s.recovered===0)&&BigInt(s.count+s.invalidations)<=verified-start);
  }
  return row;
}
