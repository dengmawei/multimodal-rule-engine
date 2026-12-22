import {configForPage} from './configuration-wire.js';

const supported=['string','integer','number','boolean'];
const scalar=value=>['string','number','boolean'].includes(typeof value);
export const kindName={string:'文本',integer:'整数',number:'数值',boolean:'开关'};
export const isField=key=>/(?:^field|Field|_field)(?:Name|Path|_name|_path)?$/.test(key);

/** 字段路径只是配置值。来源相同还要求节点、包、代次、端口与字段声明均未改变。 */
export function sourceKey(field) {
  return JSON.stringify([
    field.node?.nodeId ?? field.id, field.node?.packageDigest,
    field.node?.catalogGeneration, field.revision, field.fromPort, field.toPort,
    field.path, field.kind, field.type, field.meaning, field.unit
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
    if(errors.some(issue=>issue.edgeId===edge.edgeId
      ||(issue.nodeId===edge.from.nodeId&&['BINDING_MISSING','SNAPSHOT_MISMATCH','MEMBERS_CHANGED','BLOCKED_BY_UPSTREAM'].includes(issue.code))))continue;
    const from=graph.nodes.find(n=>n.nodeId===edge.from.nodeId);
    const node=analysis?.nodes?.find(n=>n.nodeId===from?.nodeId&&n.packageDigest===from.packageDigest&&n.catalogGeneration===from.catalogGeneration);
    const port=node?.ports.find(p=>p.direction==='OUTPUT'&&p.portId===edge.from.portId);
    if(port?.guidance){
      const target=graph.nodes.find(n=>n.nodeId===nodeId);
      const resolved=analysis.nodes.find(n=>n.nodeId===nodeId&&n.packageDigest===target?.packageDigest
        &&n.catalogGeneration===target?.catalogGeneration);
      if(!resolved?.ports.some(p=>p.direction==='INPUT'&&p.portId===edge.to.portId))continue;
      const check=port.guidance.checks.find(row=>row.nodeId===nodeId&&row.portId===edge.to.portId);
      if(check&&check.code!=='MATCH')continue;
    }
    for(const field of port?.fields??[]){
      result.push({...field,node:from,fromPort:port.portId,toPort:edge.to.portId});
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
