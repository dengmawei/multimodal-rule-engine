import {configForPage} from './configuration-wire.js';

const count=value=>Number.isSafeInteger(value)&&value>=0;
const passed=value=>value==='PASSED'||value==='PASS';
const failed=value=>value==='FAILED'||value==='FAIL';

export const verdictLabel={
  PASSED:'样本断言通过',FAILED:'预期不符',INCONCLUSIVE:'证据不足',NOT_EVALUATED:'未设预期'
};

// 截断后的次数只是下界。已经超出预期可确定不符，尚未观察到不代表次数为零。
export function assertionVerdict(row,complete){
  const {expectedOccurrences:expected,observedOccurrences:actual,status}=row;
  if(expected==null)return 'NOT_EVALUATED';
  if(!count(actual)||!count(expected))return 'INCONCLUSIVE';
  if(actual>expected)return 'FAILED';
  if(!complete)return 'INCONCLUSIVE';
  if(failed(status)||actual!==expected)return 'FAILED';
  return passed(status)?'PASSED':'INCONCLUSIVE';
}

/** 服务端负责执行和按值比对。前端只能收紧结论，不能用成功响应替代观测范围和结算证据。 */
export function debugVerdict(report,declared=null){
  const {session,evidence,effects,assertions}=report;
  const gaps=[];
  if(session.phase!=='COMPLETED'||report.execution!=='COMPLETED')gaps.push('执行未完成');
  if(!session.runScope||!session.operationId)gaps.push('缺少隔离运行身份');
  if(report.businessCompleteness!=='COMPLETE')gaps.push('业务范围不完整');
  if(report.captureCompleteness!=='COMPLETE'||report.truncated!==false||report.limitations.length||
      effects.length!==report.totalEffects||new Set(effects.map(e=>e?.effectId)).size!==effects.length||
      effects.some(e=>!e?.effectId||!e.nodeId||!e.eventPayload))gaps.push('捕获受限或明细缺失');
  if(!evidence||!['admitted','settled','committedFrames','confirmedFrames','heldReferences','releasedReferences']
    .every(key=>count(evidence[key]))||evidence.admitted!==evidence.settled||
      evidence.committedFrames!==evidence.confirmedFrames||evidence.heldReferences!==0||
      session.releaseState!=='RELEASED')gaps.push('结算、帧确认或引用释放证据不足');
  if(assertions.some(row=>row.observedOccurrences>report.totalEffects))gaps.push('断言次数超出捕获范围');
  if(declared&&(declared.length!==assertions.length||declared.some((row,i)=>
    ['recordKind','entity','field','expectedOccurrences'].some(key=>row[key]!==assertions[i][key])))){
    gaps.push('报告与提交的断言范围不一致');
  }

  const rows=assertions.map(row=>assertionVerdict(row,!gaps.length));
  const status=rows.includes('FAILED')||failed(report.assertionStatus)?'FAILED'
    :!rows.length?'NOT_EVALUATED'
    :!gaps.length&&passed(report.assertionStatus)&&rows.every(passed)?'PASSED':'INCONCLUSIVE';
  return {status,rows,gaps};
}

export function expectedMeans(text,size){
  if(!text.trim())return [];
  const tokens=text.trim().split(/[，,\s]+/);
  if(tokens.length!==size)throw new Error('请按输入顺序为每条报文设置预期，无结果填「无」。');
  return tokens.map(token=>{
    if(token==='无')return null;
    if(!/^-?\d+(?:\.\d+)?$/.test(token))throw new Error('预期只接受温度数字或「无」。');
    try{return configForPage('{"temperature":'+token+'}').temperature;}
    catch{throw new Error('请填写可精确表示的温度。');}
  });
}

const sameReading=(a,b)=>b&&['position','assetId','businessPointId','deviceId','pointCode','sampleTime','temperature']
  .every(key=>a[key]===b[key]);

// GraphApi 已核对修订、计划、截止节点、原文与位置。再按冻结成员及目标绑定核验每步归属。
export function pointVerdict(result,preview,expected,stage){
  const {group,input,output}=preview;
  function check(ok){if(!ok)throw new Error('RESPONSE_INVALID');}
  check(result.snapshotDigest===input.snapshot.contentDigest&&result.groupId===group.groupId);
  const members=new Set(group.members);
  check(members.size===group.members.length&&members.size>0);
  const targets=new Map(output.targets.map(t=>[t.id,t.bindingRevision]));
  const latest=new Map();
  const rows=result.steps.map(step=>{
    const reading=step.reading;
    if(reading){
      check(members.has(reading.assetId)&&reading.position===step.position);
      latest.set(reading.assetId,reading);
    }
    const assets=new Set(step.members.map(m=>m.assetId));
    check(assets.size===step.members.length&&assets.size===(stage===0||!reading?0:members.size));
    for(const member of step.members){
      const sample=latest.get(member.assetId);
      check(members.has(member.assetId)&&(sample?sameReading(sample,member.sample):member.sample===null));
      if(sample){
        const age=BigInt(reading.sampleTime)-BigInt(sample.sampleTime);
        check(age>=0n&&member.status===(age<BigInt(group.validForMillis)?'VALID':'EXPIRED'));
      }
    }
    check(step.complete===(assets.size>0&&step.members.every(item=>item.status==='VALID')));
    check((step.meanC!==null)===(stage!==0&&stage!==1&&step.complete));
    check((step.output!==null)===((stage===-1||stage===3)&&step.complete));
    if(step.output){
      const actual=step.output.targets;
      check(step.output.ruleVersion===output.ruleVersion&&targets.size>0&&targets.size===output.targets.length
        &&actual.length===targets.size&&new Set(actual.map(t=>t.id)).size===targets.size
        &&actual.every(t=>targets.get(t.id)===t.bindingRevision));
    }
    if(!expected.length)return 'NOT_EVALUATED';
    if(!reading)return 'INCONCLUSIVE';
    return step.meanC===expected[step.position]?'PASSED':'FAILED';
  });
  const covered=rows.length===expected.length&&rows.every(passed)&&result.steps.some(step=>step.meanC!==null);
  const status=!expected.length?'NOT_EVALUATED':rows.includes('FAILED')?'FAILED':covered?'PASSED':'INCONCLUSIVE';
  return {status,rows};
}

/** 只保留当前空间的结论摘要，不缓存现场输入、效果载荷或授权。不能用于签发写权限。 */
export function templateCheck(space,state,summary){
  const {draft,analysis,localRevision}=state;
  if(!draft||state.conflict||state.dirty||!state.analysisCurrent||state.analyzing||state.error||
    analysis?.status!=='VALID'||!analysis.plan?.planFingerprint||analysis.diagnostics.some(i=>i.severity==='ERROR')){
    return '请先校验并保存当前草稿';
  }
  if(!summary)return '尚无本修订的试算报告';
  if(summary.space!==space||summary.graphId!==draft.graphId||summary.graphRevision!==draft.revision||
    summary.localRevision!==localRevision||summary.planFingerprint!==analysis.plan.planFingerprint)return '报告已失效，请重新试算';
  if(summary.selectedNodeId!=null)return '仅覆盖所选节点，请执行整图试算';
  if(summary.status!=='PASSED')return verdictLabel[summary.status]||'证据不足';
  const ids=analysis.plan.stages.flatMap(stage=>stage.nodeIds);
  if(!draft.graph.nodes.length||ids.length!==draft.graph.nodes.length||
    draft.graph.nodes.some(node=>!ids.includes(node.nodeId)||!analysis.nodes?.some(n=>n.nodeId===node.nodeId
      &&n.packageDigest===node.packageDigest&&n.catalogGeneration===node.catalogGeneration)))return '节点或阶段覆盖不足';
  return '';
}
