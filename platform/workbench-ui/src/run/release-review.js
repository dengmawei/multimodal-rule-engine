import {exactFields,identity,revision} from '../preview/wire-values.js';
import {configForPage} from '../graph/configuration-wire.js';

export const preferences={BALANCED:'均衡',LOW_LATENCY:'低延迟',HIGH_THROUGHPUT:'高吞吐',RESOURCE_SAVING:'资源节约'};
export const decisions={RETRIAL:'需要重新试算',KEEP:'保留原报告',REUSE:'允许复用原报告'};
export const changes={
  FIRST_RELEASE:'首次发布',FORMULA:'计算公式',INPUT_SCOPE:'输入范围',TIME_POLICY:'时间策略',
  ALARM_STATE:'告警状态',METER_STATE:'计量状态',LAYOUT:'布局',DESCRIPTION:'说明',TARGET:'目标绑定'
};
const digest=value=>typeof value==='string'&&/^sha256:[a-f0-9]{64}$/.test(value);
const requireValid=ok=>{if(!ok)throw new Error('INVALID_RELEASE_REVIEW');};
const targetChecks=['mappingValid','writeAllowed','pathChecked','capable'];
const approved=target=>targetChecks.every(key=>target[key]===true);

// 复核结论归控制端。只接受与当前空间、规则及精确计划对应的工作台 v2 复核记录。
export function checkReview(envelope,space,graph){
  exactFields(envelope,['formatVersion','kind','data']);
  requireValid(envelope.formatVersion===2&&envelope.kind==='review');
  const data=envelope.data;
  exactFields(data,['candidate','previousReportId','changes','target','decision','reason']);
  const {candidate,previousReportId,changes:fields,target,decision,reason}=data;
  exactFields(candidate,['graph','planFingerprint','packageDigest','resourceSnapshotId']);
  exactFields(candidate.graph,['spaceId','graphId','graphRevision']);
  requireValid(candidate.graph.spaceId===space&&candidate.graph.graphId===graph&&
    digest(candidate.planFingerprint)&&digest(candidate.packageDigest));
  identity(candidate.resourceSnapshotId);
  revision(candidate.graph.graphRevision);
  if(previousReportId!==null)identity(previousReportId);
  requireValid(Array.isArray(fields)&&fields.length&&new Set(fields).size===fields.length&&
    fields.every(field=>typeof field==='string'&&Object.hasOwn(changes,field))&&
    Object.hasOwn(decisions,decision)&&typeof decision==='string'&&typeof reason==='string'&&reason.trim());
  requireValid(fields.includes('TARGET')===(target!==null));
  if(target!==null){
    exactFields(target,['bindingRevision',...targetChecks]);
    revision(target.bindingRevision);
    requireValid(targetChecks.every(key=>typeof target[key]==='boolean'));
  }
  if(previousReportId&&fields.every(field=>['LAYOUT','DESCRIPTION'].includes(field))){
    requireValid(decision==='KEEP');
  }else if(decision!=='RETRIAL'){
    requireValid(decision==='REUSE'&&previousReportId&&fields.length===1&&target&&approved(target));
  }
  return data;
}

function calendarName(calendar){
  if(calendar===null)return '未引用';
  if(calendar===undefined)return '未提供';
  const views={SHIFT:'班次',PRODUCTION_DAY:'生产日',NATURAL_DAY:'自然日'};
  const view=identity(calendar.view);
  return identity(calendar.resourceId)+' V'+identity(calendar.version)+' · '+(Object.hasOwn(views,view)?views[view]:view);
}

// 旧接口没有候选集合，继续走原保存稿。声明了集合却缺少依据时不可降级到旧发布路径。
export function checkRelease(row,space){
  // 受管运行未开放点规则命令，禁止通过旧版发布或启动路径代办。
  requireValid(!Object.hasOwn(row,'managedTransfer'));
  for(const version of [row.run,row.published]){
    if(version?.preference!=null)requireValid(Object.hasOwn(preferences,identity(version.preference)));
    calendarName(version?.calendar);
  }
  if(!Object.hasOwn(row,'releaseReview'))return;
  const release=row.releaseReview;
  exactFields(release,['baseFingerprint','actions','choices']);
  requireValid(digest(release.baseFingerprint)&&Array.isArray(release.actions)&&
    release.actions.every(action=>['PUBLISH','START'].includes(action)));
  const {choices}=release;
  requireValid(Array.isArray(choices)&&choices.length<=4);
  const plans=new Set(),seen=new Set();
  for(const choice of choices){
    exactFields(choice,['preference','review','targets','calendar','reportId']);
    const review=checkReview(choice.review,space,row.graphId);
    const {planFingerprint}=review.candidate;
    requireValid(Object.hasOwn(preferences,identity(choice.preference))&&
      !plans.has(planFingerprint)&&!seen.has(choice.preference));
    plans.add(planFingerprint);
    seen.add(choice.preference);
    requireValid(Array.isArray(choice.targets)&&choice.targets.length&&
      choice.targets.every(t=>typeof t==='string'&&t.trim()));
    calendarName(choice.calendar);
    if(choice.reportId!==null){
      identity(choice.reportId);
      requireValid((choice.reportId===review.previousReportId)===(review.decision!=='RETRIAL'));
    }
  }
}

export function matchesDraft(release,choice,draft,fingerprint){
  return !!choice&&fingerprint===release.baseFingerprint&&
    draft.revision===choice.review.data.candidate.graph.graphRevision;
}

export function releaseBlock(row,choice,draft,fingerprint){
  const release=row.releaseReview;
  if(!release)return '';
  if(!release.actions.includes('PUBLISH'))return '当前无发布权限。';
  if(!choice)return '该偏好没有已核准的计划，请选择其他偏好或重新编译。';
  const review=choice.review.data;
  if(!matchesDraft(release,choice,draft,fingerprint))
    return '复核依据与保存稿不一致，请保存后重查版本。';
  if(review.target&&!approved(review.target))return '目标映射、写权、路径或能力未通过复核。';
  if(!choice.reportId)return '尚缺匹配的试算报告，请先完成试算并重查版本。';
  return '';
}

// 旧图只展示有明确语义的已保存目标，不从显示名称、当前目录或最新日历推断冻结版本。
function savedTargets(draft){
  try{
    return draft.graph.nodes.flatMap(node=>{
      if(!['gewu.result.publish','gewu.result.output'].includes(node.operatorType))return [];
      const config=configForPage(node.configJson);
      const targets=node.operatorType==='gewu.result.output'?config.targets:
        [{id:config.target,bindingRevision:config.bindingRevision}];
      return targets.map(t=>identity(t.id)+' R'+identity(t.bindingRevision));
    });
  }catch{return [];}
}

export function versionFields(row,draft,choice){
  const old=row.run;
  const targets=choice?.targets??savedTargets(draft);
  const list=items=>items?.length?[...items].sort().join('、'):'未提供';
  return [
    ['规则修订',old&&'R'+old.graphRevision,'R'+draft.revision],
    ['目标绑定',old&&list(old.targets),list(targets)],
    ['运行偏好',old&&(preferences[old.preference]??'未提供'),preferences[choice?.preference]??'未提供'],
    ['业务日历',old&&calendarName(old.calendar),calendarName(choice?.calendar)]
  ].map(([name,before,after])=>({name,before:before??'未运行',after,changed:before!==after}));
}
