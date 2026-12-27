import {configForPage} from './configuration-wire.js';
import {canonicalWireValue} from '../preview/wire-values.js';
import {modeNames,timeMode,timeNames} from './branch-time.js';

// 本地序号属于当前编辑器，不能作为服务端修订提交。表单和画布共享同一条编辑历史。
export function draftRevision(space,state){
  if(!state.draft)return null;
  const {graphId,revision}=state.draft;
  return Object.freeze({space,graphId,revision,localRevision:state.localRevision});
}

export function fieldChange(base,node,parameter,value){
  const {nodeId,packageDigest,catalogGeneration,configJson}=node;
  return Object.freeze({base,nodeId,packageDigest,catalogGeneration,configJson,parameter,value});
}

// 仅开放已知关联包的时效参数。其余参数走原包配置页、字段继承和服务端校验。
export function changeValidity(space,state,event){
  const current=draftRevision(space,state);
  const node=state.draft?.graph.nodes.find(row=>row.nodeId===event.nodeId);
  if(!current||Object.keys(current).some(k=>current[k]!==event.base?.[k])||
      node?.operatorType!=='gewu.member.association'||event.parameter!=='validForMillis'||
      ['packageDigest','catalogGeneration','configJson'].some(k=>event[k]!==node[k])){
    throw new Error('STALE_NODE_CONFIG');
  }
  if(!Number.isSafeInteger(event.value)||event.value<0)throw new Error('VALIDITY_INVALID');
  const config=configForPage(node.configJson);
  return {node,configJson:canonicalWireValue({...config,validForMillis:event.value})};
}

/** 以节点和端口身份解释当前配置。未声明的复杂配置只交给包页面，不展开现场原文。 */
export function ruleFields(graph,analysis){
  return graph.nodes.map(node=>{
    const proof=analysis?.nodes?.find(row=>row.nodeId===node.nodeId&&row.packageDigest===node.packageDigest
      &&row.catalogGeneration===node.catalogGeneration);
    const stage=analysis?.plan?.stages.find(s=>s.nodeIds.includes(node.nodeId));
    const incoming=graph.edges.filter(edge=>edge.to.nodeId===node.nodeId);
    const downstream=graph.edges.filter(edge=>edge.from.nodeId===node.nodeId);
    const info=[];
    let seconds;
    try{
      const raw=configForPage(node.configJson);
      const config=proof?configForPage(proof.normalizedConfigJson):raw;
      const time=raw.branchTime;
      if(time&&Object.hasOwn(timeNames,time.timeSource)&&['TIMELY','STRICT'].includes(time.policy)&&typeof time.waitMillis==='string'){
        info.push(timeNames[time.timeSource],modeNames[timeMode(time)]);
        if(time.waitMillis!=='0')info.push(time.waitMillis+' 毫秒');
      }
      if(node.operatorType==='asset.input'&&Array.isArray(raw.roles)){
        for(const role of raw.roles)info.push(role.id+' · '+role.unit);
      }
      if(node.operatorType==='gewu.member.association'){
        if(Number.isSafeInteger(raw.validForMillis))seconds=raw.validForMillis/1000;
        if(Array.isArray(config.members))info.push(config.groupId+' · 分母 '+config.members.length);
        if(config.trigger==='EACH_NEW_SAMPLE')info.push('每次新采样触发');
        if(config.missing==='WAIT_FOR_ALL')info.push('等待全员有效');
      }else if(node.operatorType==='gewu.point.input'){
        info.push(config.snapshot?'快照 R'+config.snapshot.revision:'待绑定',config.fieldPath);
      }else if(node.operatorType==='gewu.set.mean'&&config.weight==='EQUAL_PER_ASSET'){
        info.push('逐泵等权',config.valueField,config.unit);
      }else if(node.operatorType==='gewu.result.output'&&Array.isArray(config.targets)){
        info.push('拟输出至 '+config.targets.length+' 个目标');
      }else{
        for(const [key,value] of Object.entries(config)){
          if(isField(key)&&typeof value==='string')info.push(key+' = '+value);
        }
      }
    }catch{info.push('配置需在节点中核对');}
    return {node,proof,stage,incoming,downstream,seconds,info:info.filter(Boolean)};
  });
}

const supported=['string','integer','number','boolean'];
const scalar=value=>['string','number','boolean'].includes(typeof value);
export const kindName={string:'文本',integer:'整数',number:'数值',boolean:'开关'};
export const isField=key=>/(?:^field|Field|_field)(?:Name|Path|_name|_path)?$/.test(key);

/** 字段路径只是配置值。来源相同还要求节点、包、代次、端口与字段声明均未改变。 */
export function sourceKey(field) {
  return JSON.stringify([
    field.node?.nodeId ?? field.id, field.node?.packageDigest,
    field.node?.catalogGeneration, field.revision, field.fromPort, field.toPort,
    field.path, field.kind, field.type, field.meaning, field.unit,
    ...(field.outputSpec?[canonicalWireValue(field.outputSpec)]:[])
  ]);
}

// 仅把包显式声明的标量映射成控件。复杂联合约束、任意键和精确数值继续交给随包页。
export function formModel(raw,baseline) {
  const schema=configForPage(raw);
  const complex=s=>['$ref','oneOf','anyOf','allOf','not','if','then','else','dependentRequired'].some(key=>Object.hasOwn(s,key));
  const props=schema.properties;
  if(schema.type!=='object'||!props||complex(schema)||Object.keys(props).length>128||
    Object.keys(baseline).some(k=>!Object.hasOwn(props,k))||
    (!Object.keys(props).length&&schema.additionalProperties!==false))throw new Error('CUSTOM_FORM');
  const fields=Object.entries(props).map(([key,rule])=>{
    if(['__proto__','constructor','prototype'].includes(key)||!rule||complex(rule)||!supported.includes(rule.type)
       ||(rule.enum&&!rule.enum.every(scalar))||[baseline,rule].some((src,i)=>{
         const k=i?'default':key;
         return Object.hasOwn(src,k)&&typeof src[k]!==(['integer','number'].includes(rule.type)?'number':rule.type);
       }))throw new Error('CUSTOM_FORM');
    const value=Object.hasOwn(baseline,key)?baseline[key]:rule.const??rule.default;
    if(Object.hasOwn(rule,'const')&&(!scalar(rule.const)||value!==rule.const))throw new Error('CUSTOM_FORM');
    const required=schema.required?.includes(key)??false;
    const limits=[];
    if(rule.minimum!=null)limits.push('最小 '+rule.minimum);
    if(rule.maximum!=null)limits.push('最大 '+rule.maximum);
    if(rule.exclusiveMinimum!=null)limits.push('大于 '+rule.exclusiveMinimum);
    if(rule.exclusiveMaximum!=null)limits.push('小于 '+rule.exclusiveMaximum);
    if(rule.multipleOf!=null)limits.push('步进 '+rule.multipleOf);
    if(rule.minLength)limits.push('至少 '+rule.minLength+' 个字符');
    if(rule.maxLength)limits.push('最多 '+rule.maxLength+' 个字符');
    if(rule.examples?.length)limits.push('示例 '+rule.examples.filter(scalar).slice(0,3).join('、'));
    return {key,rule,inherited:null,title:rule.title||key,required,limits,enabled:required||value!==undefined,
      value:value??(rule.type==='boolean'?false:''),fixed:Object.hasOwn(rule,'const')};
  });
  return {fields,description:schema.description||''};
}

export function readForm(fields) {
  const result={};
  for(const f of fields){
    if(!f.enabled&&!f.required)continue;
    let value=f.value;
    const fail=reason=>{throw new Error('「'+f.title+'」'+reason);};
    if(f.rule.type==='number'||f.rule.type==='integer'){
      if(!/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(String(value)))fail('请填写数字');
      try{value=configForPage('{"n":'+String(value)+'}').n;}catch{fail('请填写可精确表示的数字');}
      if(typeof value!=='number')fail('请填写数字');
      if(f.rule.type==='integer'&&!Number.isSafeInteger(value))fail('请填写整数');
      if(value<f.rule.minimum||value>f.rule.maximum||value<=f.rule.exclusiveMinimum||value>=f.rule.exclusiveMaximum)fail('超出允许范围');
    }
    if(f.rule.type==='string'&&([...value].length<f.rule.minLength||[...value].length>f.rule.maxLength))fail('长度不符合要求');
    if(f.rule.enum&&!f.rule.enum.includes(value))fail('请选择允许的值');
    result[f.key]=value;
  }
  return result;
}

export function upstreamFields(graph,analysis,nodeId){
  const result=[];
  const errors=(analysis?.diagnostics??[]).filter(issue=>issue.severity==='ERROR');
  for(const edge of graph.edges.filter(e=>e.to.nodeId===nodeId)){
    // 结果包要先选字段才能描述输入。允许用本次已解析的上游修复映射，不把候选视为连线通过。
    const mapping=edge.to.portId==='result'&&graph.nodes.some(n=>n.nodeId===nodeId&&n.operatorType==='gewu.result.publish');
    if(errors.some(issue=>(!mapping&&issue.edgeId===edge.edgeId)
      ||(issue.nodeId===edge.from.nodeId&&['BINDING_MISSING','SNAPSHOT_MISMATCH','MEMBERS_CHANGED','BLOCKED_BY_UPSTREAM'].includes(issue.code))))continue;
    const from=graph.nodes.find(n=>n.nodeId===edge.from.nodeId);
    const node=analysis?.nodes?.find(n=>n.nodeId===from?.nodeId&&n.packageDigest===from.packageDigest&&n.catalogGeneration===from.catalogGeneration);
    const port=node?.ports.find(p=>p.direction==='OUTPUT'&&p.portId===edge.from.portId);
    if(port?.guidance&&!mapping){
      const target=graph.nodes.find(n=>n.nodeId===nodeId);
      const resolved=analysis.nodes.find(n=>n.nodeId===nodeId&&n.packageDigest===target?.packageDigest
        &&n.catalogGeneration===target?.catalogGeneration);
      if(!resolved?.ports.some(p=>p.direction==='INPUT'&&p.portId===edge.to.portId))continue;
      const check=port.guidance.checks.find(row=>row.nodeId===nodeId&&row.portId===edge.to.portId);
      if(check&&check.code!=='MATCH')continue;
    }
    for(const field of port?.fields??[]){
      const exact=mapping&&field.outputSpec;
      result.push({...field,...(exact&&{type:exact.type,columns:exact.columns}),
        node:from,fromPort:port.portId,toPort:edge.to.portId});
    }
  }
  return result;
}

/** 只复用原规则中唯一、同包同代次且已解析的参数。重复节点配置有歧义时留给用户手动选择。 */
export function matchingParameters(graph,reference){
  if(reference.analysis?.status!=='VALID')return [];
  const changes=[];
  for(const node of graph.nodes){
    const match=n=>n.packageDigest===node.packageDigest&&n.catalogGeneration===node.catalogGeneration;
    const accepted=reference.graph.nodes.filter(n=>match(n)&&n.operatorType===node.operatorType);
    const choices=new Set((reference.analysis.nodes??[])
      .filter(n=>match(n)&&accepted.some(a=>a.nodeId===n.nodeId))
      .map(n=>n.normalizedConfigJson));
    if(choices.size!==1)continue;
    const [configJson]=choices;
    if(configJson!==node.configJson)changes.push({node,configJson});
  }
  return changes;
}
