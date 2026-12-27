import {exactFields,identity} from '../preview/wire-values.js';
import {resolvedNode,sameEnd} from './port-contract.js';

export const timeNames={SAMPLE:'采样时间',FIRST_RECEIPT:'首次接收时间'};
export const progressNames={VERIFIED_MARKER:'已核验标记',BOUNDED_DISORDER:'有界乱序承诺',NONE:'无可信进度'};
export const modeNames={NOW:'到点立即计算',DELAY:'延迟后按截止已收',STRICT:'等待可信进度'};
const millis=value=>typeof value==='string'&&/^(0|[1-9]\d{0,18})$/.test(value)&&BigInt(value)<=9223372036854775807n;
const requireValid=ok=>{if(!ok)throw new Error('RESPONSE_INVALID');};

// 能力只从本次解析读取。按取时方式分别核对所有入边，禁止从草稿、心跳或运行时钟推断。
export function checkBranchTime(value,array){
  exactFields(value,['timeSources','maxWaitMillis']);
  requireValid(millis(value.maxWaitMillis)&&array(value.timeSources,2).length);
  const sources=new Set();
  for(const source of value.timeSources){
    exactFields(source,['timeSource','inputs']);
    requireValid(typeof source.timeSource==='string'&&Object.hasOwn(timeNames,source.timeSource)&&!sources.has(source.timeSource));
    sources.add(source.timeSource);
    const seen=new Set();
    for(const row of array(source.inputs,128)){
      exactFields(row,['edgeId','progressSource']);
      requireValid(!seen.has(identity(row.edgeId))&&typeof row.progressSource==='string'&&Object.hasOwn(progressNames,row.progressSource));
      seen.add(row.edgeId);
    }
  }
}

export function timeMode(value){
  return value.policy==='STRICT'?'STRICT':value.waitMillis==='0'?'NOW':'DELAY';
}

export function timeContext(graph,node,analysis,blocked=new Set()){
  const proof=resolvedNode(node,analysis);
  const capability=proof?.branchTime;
  if(!capability)return null;
  const edges=graph.edges.filter(e=>e.to.nodeId===node.nodeId);
  const inputs=proof.ports.filter(p=>p.direction==='INPUT');
  const missing=inputs.filter(p=>edges.filter(e=>e.to.portId===p.portId).length<(p.guidance?.min??1));
  const errors=analysis.diagnostics.filter(i=>i.severity==='ERROR');
  const sources=capability.timeSources.map(({timeSource,inputs:records})=>{
    const dependencies=edges.map(edge=>{
      const upstream=graph.nodes.find(n=>n.nodeId===edge.from.nodeId);
      const port=upstream&&resolvedNode(upstream,analysis)?.ports.find(p=>p.direction==='OUTPUT'&&p.portId===edge.from.portId);
      const check=port?.guidance?.checks.find(c=>sameEnd(c,edge.to));
      const ok=port&&!blocked.has(edge.from.nodeId)&&inputs.some(p=>p.portId===edge.to.portId)&&(!check||check.code==='MATCH')&&
        !errors.some(i=>i.nodeId===edge.from.nodeId||i.edgeId===edge.edgeId);
      const progress=ok&&records.find(r=>r.edgeId===edge.edgeId)?.progressSource;
      return {edge,progress:progress||'NONE'};
    });
    const trusted=!blocked.has(node.nodeId)&&analysis.status!=='FAILED'&&dependencies.length>0&&!missing.length&&
      records.length===edges.length&&dependencies.every(d=>d.progress!=='NONE')&&
      !errors.some(i=>i.nodeId===node.nodeId&&['TRUSTED_PROGRESS_REQUIRED','BLOCKED_BY_UPSTREAM','INPUT_CARDINALITY'].includes(i.code));
    return {timeSource,dependencies,missing,trusted};
  });
  return {sources,maxWaitMillis:capability.maxWaitMillis};
}

export function timeError(context,value){
  try{exactFields(value,['timeSource','policy','waitMillis']);}
  catch{return '时间配置不完整或含未知字段，请核对原配置。';}
  const source=context?.sources.find(s=>s.timeSource===value.timeSource);
  if(!source)return '当前修订没有对应取时能力，请重新预览。';
  if(!['TIMELY','STRICT'].includes(value.policy))return '未知结算方式，请核对原配置。';
  if(value.policy==='STRICT'&&!source.trusted)return '缺少可信进度，不能采用完整性优先。请核对来源或明确选择按截止已收。';
  if(!millis(value.waitMillis)||BigInt(value.waitMillis)>BigInt(context.maxWaitMillis)
      ||(value.policy==='STRICT'&&value.waitMillis==='0'))return '等待须为上限内的整数毫秒，完整策略须大于零。';
  return '';
}
