import {canonicalWireValue,exactFields,identity,revision} from '../preview/wire-values.js';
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
  for(const node of graph.nodes){
    const pin=input.packages[node.operatorType];
    requireValue(pin&&pin.catalogGeneration===node.catalogGeneration&&pin.packageDigest===node.packageDigest);
  }
  return {...result,change:{editor,graph}};
}

// 服务器先按键排序再摘要。配置串已由生成接口规范化，保持精确数值的原文。
export function scenarioWire(value){
  return JSON.stringify(value,(_key,item)=>item&&typeof item==='object'&&!Array.isArray(item)
    ?Object.fromEntries(Object.keys(item).sort().map(k=>[k,item[k]])):item);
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

export function patchConfigs(graph,changes){
  const ids=Object.keys(changes);
  requireValue(ids.length&&ids.every(id=>graph.nodes.some(n=>n.nodeId===id)));
  return {...graph,nodes:graph.nodes.map(node=>Object.hasOwn(changes,node.nodeId)?
    {...node,configJson:canonicalWireValue({...configForPage(node.configJson),...changes[node.nodeId]})}:node)};
}

export function strictNodes(graph){
  return graph.nodes.filter(n=>JSON.parse(n.configJson)?.policy==='STRICT').map(n=>n.nodeId);
}

export function checkStrict(graph,projection){
  const ids=strictNodes(graph);
  return projection?.status==='PRECHECKED'&&ids.length>0&&ids.every(id=>projection.clocks[id]==='EVENT_TIME');
}
