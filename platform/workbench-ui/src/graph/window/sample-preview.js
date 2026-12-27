import {weighted,positive} from './window-config.js';

export function matchesSample(binding,form,script){
  return script?.startMillis===binding.startMillis&&script.endMillis===binding.startMillis+form.windowMillis
    &&script.snapshotId===binding.snapshotId&&script.groupId===binding.groupId
    &&script.fieldPath===binding.fieldPath&&script.unit===binding.unit;
}

// 仅在受权样本内做口径演算。标记顺序、可信进度和全员结束依据来自样本脚本，
// 不以浏览器时钟、到达时间或够用的参与数代替，也不写入草稿或运行结果。
export function previewSample(binding,form,script,policy,observedAtMillis,processIndex=0){
  const {startMillis,inputs}=binding;
  const endMillis=startMillis+form.windowMillis;
  const boundary=script?.boundaries?.[policy];
  const unavailable=reason=>({reason,rows:[],members:[],value:null});
  if(!boundary||!matchesSample(binding,form,script))
    return unavailable('当前窗口没有匹配的授权样本。');
  if(script.observationStartMillis>startMillis)return unavailable('运行从窗中开始，跳过未完整观测的首窗。');

  const {markerSeq,recordedAtMillis,completedAtMillis}=boundary;
  const process=processIndex>0;
  const throughMillis=process?startMillis+form.refreshMillis*processIndex:endMillis;
  if(!Number.isSafeInteger(observedAtMillis)||!positive(markerSeq)||!Number.isSafeInteger(recordedAtMillis)
      ||recordedAtMillis<endMillis||!Number.isSafeInteger(script.observationStartMillis)
      ||(process&&(!positive(processIndex)||!positive(form.refreshMillis)||throughMillis>=endMillis
        ||observedAtMillis!==throughMillis))
      ||!Array.isArray(script.readings))return unavailable('样本的时间或截止依据不完整。');

  const markerSeen=recordedAtMillis<=observedAtMillis;
  const closed=markerSeen&&(policy==='TIMELY'?
    Number.isSafeInteger(boundary.cutoffMillis)&&boundary.cutoffMillis>=endMillis&&boundary.cutoffMillis<=recordedAtMillis:
    policy==='STRICT'&&Number.isSafeInteger(boundary.trustedThroughMillis)&&boundary.trustedThroughMillis>=endMillis);
  const settled=closed&&Number.isSafeInteger(completedAtMillis)&&completedAtMillis>=recordedAtMillis
    &&completedAtMillis<=observedAtMillis;

  const byDevice=new Map(inputs.map(input=>[input.deviceId,[]]));
  const rows=[],events=new Set();
  let previousSeq=0;
  for(const row of script.readings){
    const {eventId,deviceId,sampledAtMillis,takenAtMillis,seq,value}=row;
    if(!byDevice.has(deviceId)||!eventId||events.has(eventId)||!Number.isFinite(value)
        ||!Number.isSafeInteger(sampledAtMillis)||!Number.isSafeInteger(takenAtMillis)
        ||!positive(seq)||seq<=previousSeq||seq===markerSeq
        ||(seq<markerSeq?takenAtMillis>recordedAtMillis:takenAtMillis<recordedAtMillis))
      return unavailable('样本身份、成员或接管顺序有冲突。');
    events.add(eventId);
    previousSeq=seq;
    if(takenAtMillis>observedAtMillis)continue;
    const excluded=closed&&seq>markerSeq;
    const outside=sampledAtMillis>=throughMillis||(form.method!==weighted&&sampledAtMillis<startMillis);
    rows.push({...row,reason:excluded?'在标记后接管，定稿不改写':outside?'不在本次区间':'已接管'});
    if(!excluded&&!outside)byDevice.get(deviceId).push(row);
  }

  const duration=throughMillis-startMillis;
  const members=inputs.map(input=>{
    const readings=byDevice.get(input.deviceId);
    // 本样本的一台泵只有一路字段，同刻按接管顺序接替。跨窗沿用原始失效点，不反填窗首。
    readings.sort((a,b)=>a.sampledAtMillis-b.sampledAtMillis||a.seq-b.seq);
    const segments=[];
    let total=0,covered=0;
    for(const [index,row] of readings.entries()){
      if(form.method!==weighted){
        total+=row.value;
        continue;
      }
      const from=Math.max(startMillis,row.sampledAtMillis);
      const to=Math.min(throughMillis,row.sampledAtMillis+input.validityMillis,
        readings[index+1]?.sampledAtMillis??throughMillis);
      if(to<=from)continue;
      segments.push({from,to,value:row.value,eventId:row.eventId});
      covered+=to-from;
      total+=row.value*(to-from);
    }
    const count=readings.filter(row=>row.sampledAtMillis>=startMillis).length;
    const divisor=form.method===weighted?covered:count;
    const eligible=divisor>0&&(form.method===weighted?
      BigInt(covered)*100n>=BigInt(duration)*BigInt(form.minimumCoveragePercent):count>=form.minimumSamples);
    return {...input,segments,readings,count,covered,eligible,mean:divisor?total/divisor:null};
  });
  const participating=members.filter(row=>row.eligible);
  // 比例用实际参与数与冻结应到数交叉相乘，不用四舍五入后的展示百分比。
  const enough=participating.length>0&&(form.minimumMembers>0?participating.length>=form.minimumMembers:
    participating.length*100>=members.length*form.memberPercent);
  const value=enough&&(process||settled)?
    participating.reduce((sum,row)=>sum+row.mean,0)/participating.length:null;
  if(members.some(m=>m.mean!==null&&!Number.isFinite(m.mean))||(value!==null&&!Number.isFinite(value)))
    return unavailable('样本超出演算精度范围。');

  const reason=process?'过程值，按共同截面替换上一版':
    !closed?(policy==='STRICT'?'等待可信进度覆盖窗尾':'等待截止标记'):
    !settled?'等待全部应到成员结束或交接完成':'已结算';
  const revision=process?processIndex:!settled?null:
    1+(form.refreshMillis?Math.floor((form.windowMillis-1)/form.refreshMillis):0);
  return {rows,members,throughMillis,duration,value,revision,participating:participating.length,
    incomplete:members.filter(row=>row.covered<duration).length,
    reason:reason+(!enough&&(settled||process)?'，参与不足，均值不可用':'')};
}
