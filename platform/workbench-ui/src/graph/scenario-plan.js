import {canonicalWireValue,copyWireValue,exactFields,identity,revision} from '../preview/wire-values.js';
import {configForPage} from './configuration-wire.js';

export const scenarios={PRESSURE:'进出口压差',REALTIME:'实时均温',WINDOW:'同窗均温',ALARM:'持续告警与计数',
  METER:'表计班次与自然日',POWER:'功率积分'};
const digest=/^sha256:[a-f0-9]{64}$/;
const requireValue=value=>{if(!value)throw new Error('RESPONSE_INVALID');};
const same=(a,b)=>canonicalWireValue(a)===canonicalWireValue(b);

export function checkForms(forms){
  for(const [kind,form] of Object.entries(forms)){
    requireValue(Object.hasOwn(scenarios,kind));
    exactFields(form,['roles','nodes']);
    requireValue(Array.isArray(form.nodes)&&form.nodes.length&&form.nodes.length<=32);
    for(const [role,unit] of Object.entries(form.roles))requireValue(identity(role)&&typeof unit==='string');
    for(const node of form.nodes){
      identity(node.nodeId);identity(node.operatorType);
      requireValue(Array.isArray(node.inputs));
    }
  }
  return forms;
}

export function checkScope(scope){
  requireValue(Object.hasOwn(scenarios,scope.selection.kind)&&digest.test(scope.bindingDigest)
    &&Number.isSafeInteger(scope.editSequence)&&scope.editSequence>=0&&Array.isArray(scope.targets));
  identity(scope.selection.groupId);revision(scope.groupRevision);
  return scope;
}

export function checkGenerated(result,input,graphDocument){
  exactFields(result,['edit','diagnostics']);
  requireValue(Array.isArray(result.diagnostics));
  for(const issue of result.diagnostics)identity(issue.code);
  if(!result.edit){requireValue(result.diagnostics.length);return result;}
  const edit=result.edit;
  exactFields(edit,['saveId','expectedRevision','title','graphJson','editorStateJson']);
  requireValue(['saveId','expectedRevision','title'].every(k=>edit[k]===input[k]));
  const editor=JSON.parse(edit.editorStateJson),graph=graphDocument(JSON.parse(edit.graphJson));
  const scope=checkScope(editor.scenarioPlan);
  requireValue(same(scope.selection,input.selection)&&scope.editSequence===0&&!scope.targets.length);
  // 来源只由工作台选取，客户端请求没有它的包引用。必须与原边、唯一审计终端一起保留。
  const attached=input.selection.kind==='WINDOW'&&graph.nodes.some(n=>n.nodeId==='source');
  if(attached){
    const expected={edgeId:'window.in',from:{nodeId:'source',portId:'out'},to:{nodeId:'window',portId:'in'}};
    requireValue(graph.nodes.length===3&&graph.edges.some(edge=>same(edge,expected))
      &&same(graph.terminals,[{nodeId:'equal',portId:'out',mode:'DISCARD_AUDITED'}]));
  }else requireValue(!graph.terminals.length);
  requireValue(new Set(graph.nodes.map(n=>n.nodeId)).size===graph.nodes.length);
  for(const node of graph.nodes){
    if(attached&&node.nodeId==='source')continue;
    const pin=input.packages[node.operatorType];
    requireValue(pin&&pin.catalogGeneration===node.catalogGeneration&&pin.packageDigest===node.packageDigest);
  }
  return {...result,change:{editor,graph}};
}

// 工作台按键排序并用 BigDecimal.stripTrailingZeros() 规范化数值。只处理数字词元，
// 保持数值串、原节点配置串和已转义文本不变。超过安全精度的配置只能沿用原文。
export function scenarioWire(value){
  const text=JSON.stringify(value,(_key,item)=>item&&typeof item==='object'&&!Array.isArray(item)
    ?Object.fromEntries(Object.keys(item).sort().map(k=>[k,item[k]])):item);
  return text.replace(/"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g,token=>{
    if(token.startsWith('"'))return token;
    const n=Number(token);
    if(Number.isInteger(n)&&!Number.isSafeInteger(n))throw new Error('CONFIG_EXACT_JSON_REQUIRED');
    return n!==0&&(n%10===0||Math.abs(n)<0.000001)?n.toExponential().toUpperCase():token;
  });
}

// 与工作台 PreparedGraphSnapshot 的 UTF-16 长度前缀和 UTF-8 摘要一致。只核对原文，不重排五字段。
export async function checkScenarioPreview(graph,input,value){
  const scope=JSON.parse(input.editorStateJson??'{}').scenarioPlan;
  const p=value.scenario;
  if(!scope){requireValue(p==null);return value;}
  checkScope(scope);
  requireValue(p&&p.kind===scope.selection.kind&&p.groupId===scope.selection.groupId
    &&p.editSequence===scope.editSequence&&Array.isArray(p.members)&&Array.isArray(p.points)
    &&Array.isArray(p.capabilities)&&p.clocks&&typeof p.clocks==='object'&&same(p.targets,scope.targets));
  if(p.status==='PRECHECKED'){
    requireValue(p.groupRevision===scope.groupRevision&&p.bindingDigest===scope.bindingDigest
      &&same(p.calendar,scope.calendar)&&digest.test(p.fingerprint)&&value.analysis.status==='PARTIAL'&&!value.analysis.plan);
  }else requireValue(p.status==='BLOCKED'&&p.fingerprint===null&&['INVALID','FAILED'].includes(value.analysis.status));
  const raw=[graph,input.expectedRevision,input.title,input.graphJson,input.editorStateJson].map(s=>s.length+':'+s).join('');
  const hash=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(raw));
  requireValue(value.inputFingerprint==='sha256:'+Array.from(new Uint8Array(hash),b=>b.toString(16).padStart(2,'0')).join(''));
  return value;
}

// 撤销、布局、换组与表单共用单调序号，原稿和历史栈保持不变。
export function numberedChange(draft,change){
  const editor=change.editor??draft.editor,plan=editor.scenarioPlan;
  if(!plan)return change;
  const editSequence=Math.max(draft.editor.scenarioPlan?.editSequence??0,plan.editSequence)+1;
  return {...change,editor:{...editor,scenarioPlan:checkScope({...plan,editSequence})}};
}

// 只允许面板显式请求省略可选参数。null 仍是普通配置值，undefined 仍交给传输校验拒绝。
export const removeParameter=Symbol('removeParameter');
export function patchConfigs(graph,changes){
  const ids=Object.keys(changes);
  requireValue(ids.length&&ids.every(id=>graph.nodes.some(n=>n.nodeId===id)));
  return {...graph,nodes:graph.nodes.map(node=>{
    if(!Object.hasOwn(changes,node.nodeId))return node;
    const next={...configForPage(node.configJson),...changes[node.nodeId]};
    for(const key of Object.keys(next))if(next[key]===removeParameter)delete next[key];
    return {...node,configJson:scenarioWire(copyWireValue(next))};
  })};
}

export function managedSource(scope,node){
  return scope?.selection.kind==='WINDOW'&&node?.nodeId==='source';
}

export function strictNodes(graph){
  return graph.nodes.filter(n=>n.nodeId!=='source'&&JSON.parse(n.configJson)?.policy==='STRICT').map(n=>n.nodeId);
}

export function checkStrict(graph,projection){
  const ids=strictNodes(graph);
  return projection?.status==='PRECHECKED'&&ids.length>0&&ids.every(id=>projection.clocks[id]==='EVENT_TIME');
}
