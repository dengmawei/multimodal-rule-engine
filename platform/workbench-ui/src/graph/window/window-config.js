import {configForPage} from '../configuration-wire.js';
import {sourceKey} from '../form-model.js';
import {unpack} from '../../shared/window-evidence.js';

export const weighted='TIME_WEIGHTED_THEN_EQUAL';
export const sampled='SAMPLE_MEAN_THEN_EQUAL';
export const positive=value=>Number.isSafeInteger(value)&&value>0;
const parameters=['method','windowMillis','minimumCoveragePercent','minimumSamples','minimumMembers','memberPercent','refreshMillis'];
const same=(a,b,keys)=>keys.every(k=>a?.[k]!=null&&a[k]===b?.[k]);
const revisions=['space','graphId','revision','localRevision'];

// binding 由宿主从当前解析和获授权的关系快照组装。失去解析、切图或换包后不展示上次成员或读数。
export function readPanel({base,node,proof,binding}){
  const packageKeys=['nodeId','packageDigest','catalogGeneration'];
  const response=binding?.preview?.response;
  if(response?.kind==='error'&&response.data?.code==='ACCESS_DENIED')return null;
  if(!same(base,binding?.base,revisions)
      ||!same(node,proof,packageKeys)||!same(node,binding,packageKeys)
      ||!same(proof,binding,['validationAttempt'])||!binding.snapshotId||!binding.groupId)return null;

  try{
    const config=configForPage(node.configJson);
    const normalized=configForPage(proof.normalizedConfigJson);
    const form=Object.fromEntries(parameters.map(key=>[key,
      Object.hasOwn(config,key)?config[key]:normalized[key]]));
    return {form,time:config.branchTime??normalized.branchTime};
  }catch{return null;}
}

// 宿主在发起预览时捕获本地版本与配置。服务端编辑序号只和原请求比较，
// 不把本地撤销序号当成服务修订。说明只用于核对，不能据此授权或执行。
export function windowPlan(binding,node){
  const ticket=binding.preview;
  if(!ticket||!same(ticket.base,binding.base,revisions)||ticket.configJson!==node.configJson)return null;
  try{
    const answer=unpack(ticket.response,'plan');
    const {plan,requiredCapabilities,explanation}=answer;
    const {space,graphId,revision}=binding.base;
    if(!ticket.previewId||answer.previewId!==ticket.previewId
        ||!Number.isSafeInteger(ticket.editSequence)||answer.editSequence!==ticket.editSequence
        ||!same(plan.graph,{spaceId:space,graphId,graphRevision:revision},['spaceId','graphId','graphRevision'])
        ||plan.packageDigest!==node.packageDigest||plan.resourceSnapshotId!==binding.snapshotId
        ||answer.scope!==binding.groupId||!/^sha256:[0-9a-f]{64}$/.test(plan.planFingerprint)
        ||typeof explanation!=='string'||!explanation.trim()||!Array.isArray(requiredCapabilities)
        ||!requiredCapabilities.every(value=>typeof value==='string'&&value.length))return null;
    return {explanation,requiredCapabilities,fingerprint:plan.planFingerprint};
  }catch{return null;}
}

export function changeSet(form,original){
  // 切换统计方法时保留另一种方法的已保存门槛，不能提交隐藏控件中尚未校验的输入。
  const inactive=form.method===weighted?'minimumSamples':'minimumCoveragePercent';
  return Object.fromEntries(parameters.filter(key=>key!==inactive&&form[key]!==original[key]).map(key=>[key,form[key]]));
}

// 窗口上游若已聚合，只可继承同一窗口定义和截面。设备、事件和各自有效期不属于同窗等值键。
export function sameWindow(left,right){
  return same(left,right,['branchId','timeSource','policy','waitMillis','anchorMillis','startMillis','endMillis',
    'method','fieldPath','type','unit','snapshotId','groupId','stage','throughMillis'])
    &&[left.anchorMillis,left.startMillis,left.endMillis,left.throughMillis].every(Number.isSafeInteger)
    &&left.startMillis<left.endMillis&&left.startMillis<left.throughMillis&&left.throughMillis<=left.endMillis
    &&(left.stage==='PROCESS'||(left.stage==='FINAL'&&left.throughMillis===left.endMillis));
}

const fail=(message,input=null)=>({message,input});

export function checkForm(form,inputs,startMillis,anchorMillis){
  if(!Array.isArray(inputs)||!inputs.length)return fail('缺少冻结成员清单，请重新预览。');
  if(![sampled,weighted].includes(form.method))return fail('请选择统计方法。');
  if(!positive(form.windowMillis)||form.windowMillis>86400000||!Number.isSafeInteger(startMillis)||!Number.isSafeInteger(anchorMillis)
      ||!Number.isSafeInteger(startMillis+3*form.windowMillis)
      ||(startMillis-anchorMillis)%form.windowMillis!==0)return fail('请核对固定周期和对齐起点。');
  if(form.refreshMillis!==0&&(!positive(form.refreshMillis)||form.refreshMillis>=form.windowMillis))
    return fail('过程刷新须短于固定周期，填 0 表示仅最终版。');
  if(!(form.minimumMembers===0&&positive(form.memberPercent)&&form.memberPercent<=100)
      &&(!positive(form.minimumMembers)||form.minimumMembers>inputs.length))return fail('最低参与门槛须在冻结成员范围内。');
  if(form.method===weighted&&(!Number.isInteger(form.minimumCoveragePercent)
      ||form.minimumCoveragePercent<0||form.minimumCoveragePercent>100))
    return fail('每泵最低覆盖须为 0 到 100 的整数。');
  if(form.method===sampled&&!positive(form.minimumSamples))return fail('每泵最低样本数须为正整数。');
  return null;
}

export function checkPanel(form,branch,binding,sources,time){
  const {inputs,startMillis,anchorMillis}=binding;
  const issue=checkForm(form,inputs,startMillis,anchorMillis);
  if(issue)return issue;
  const clock=time?.sources?.find(row=>row.timeSource===branch?.timeSource);
  if(!clock||!['TIMELY','STRICT'].includes(branch?.policy))return fail('请在公共时间表单核对取时和截止策略。');
  if(branch.policy==='STRICT'&&!clock.trusted)return fail('缺少可信进度，请核对所有上游。');
  const millis=value=>typeof value==='string'&&/^(0|[1-9]\d{0,18})$/.test(value);
  if(!millis(branch.waitMillis)||!millis(time.maxWaitMillis)||BigInt(branch.waitMillis)>BigInt(time.maxWaitMillis)
      ||(branch.policy==='STRICT'&&branch.waitMillis==='0'))return fail('请核对公共时间表单的等待上限。');

  const devices=new Set(),keys=new Set();
  const endMillis=startMillis+form.windowMillis;
  const expected={...binding,timeSource:branch.timeSource,policy:branch.policy,waitMillis:branch.waitMillis,
    method:form.method,endMillis};
  const upstreamWindows=inputs.some(input=>input.window!=null);
  const fields=new Map();
  for(const field of sources){
    const key=sourceKey(field);
    if(fields.has(key))return fail('同一来源重复接入，请核对成员与端口。');
    fields.set(key,field);
  }
  for(const input of inputs){
    if(!input.deviceId||devices.has(input.deviceId)||keys.has(input.sourceKey))
      return fail('成员或来源重复，请核对冻结清单。',input);
    devices.add(input.deviceId);
    keys.add(input.sourceKey);
    const field=fields.get(input.sourceKey);
    if(!field||field.toPort!==input.toPort||!field.unit||field.unit!==binding.unit
        ||field.path!==binding.fieldPath||field.type!==binding.type)
      return fail('上游已断开或字段、单位有变化，请重新确认。',input);
    if(form.method===weighted&&!positive(input.validityMillis))
      return fail(input.deviceId+' 缺少前值有效期，请补齐来源或选择样本平均。',input);
    if(upstreamWindows&&!sameWindow(expected,input.window))
      return fail(input.deviceId+' 的窗口、指标或修订截面不同，不能同窗关联。',input);
  }
  if(sources.length!==keys.size)return fail('存在未绑定的来源，请核对成员与端口。');
  return null;
}
