import {available,policies} from './output-model.js';
import {managedAlarm} from '../alarm/delivery.js';
import {exactFields,identity,revision} from '../../preview/wire-values.js';

function pointMembers(row) {
  if(!Object.hasOwn(row,'pointScope'))return true;
  const members=row.pointScope?.members;
  return row.kind==='POINT'&&Array.isArray(members)&&members.length>0&&members.length<=1000&&
    members.every(member=>member?.assetId&&member.businessPointId&&Array.isArray(member.inputs)&&
      member.inputs.length>0&&member.inputs.every(input=>input?.point?.assetId&&input.point.businessPointId&&input.kind));
}

export function groupTargets(rows,spaceId,objectId) {
  return rows.filter(row=>available({spaceId,objectId},row) && pointMembers(row) &&
    rows.filter(other=>other.id===row.id).length===1 &&
    Object.values(row.fields).every(spec=>spec.type!=='MEMBERS') &&
    (row.kind!=='POINT'||Object.keys(row.fields).length===1));
}

export function outputPorts(analysis) {
  return (analysis?.nodes??[]).flatMap(node=>node.ports.filter(p=>p.direction==='OUTPUT'&&p.fields?.length)
    .map(p=>({nodeId:node.nodeId,portId:p.portId,fields:p.fields.filter(f=>!f.kind)})));
}

export function matches(port,spec) {
  return (port?.fields??[]).filter(f=>(f.outputSpec?.type??f.type)===spec.type &&
    (f.unit??null)===(spec.unit??null));
}

// 与 PublicationPanel.Selection 一致。只传目标字段到源字段的映射，不在草稿里缓存写权或资源。
export function selection(row,port) {
  const fields=Object.fromEntries(Object.entries(row.fields).map(([name,spec])=>{
    const choices=matches(port,spec);
    return [name,choices.find(f=>f.path===name)?.path??''];
  }));
  return {target:row.id,revision:row.bindingRevision,fields,mode:'EVERY_RESULT',stage:'FINAL_ONLY',
    compare:[],periodMillis:0,repeat:false};
}

export function setMode(item,mode) {
  Object.assign(item,{mode,compare:[],periodMillis:mode==='PERIODIC'?5000:0,repeat:false});
}

// 已保存的目标引用是唯一基准。旧稿只有引用时显式补配，错位或未知原文不自动覆盖。
export function readPanel(editor) {
  const saved=editor.publicationPanel;
  if(!saved)return null;
  exactFields(saved,['nodeId','portId','selections']);
  identity(saved.nodeId);identity(saved.portId);
  const refs=editor.scenarioPlan.targets;
  if(!Array.isArray(saved.selections)||saved.selections.length!==refs.length)throw Error('OUTPUT_BINDING_MISMATCH');
  saved.selections.forEach((item,i)=>{
    exactFields(item,['target','revision','fields','mode','stage','compare','periodMillis','repeat']);
    revision(item.revision);
    if(identity(item.target)!==refs[i].id||item.revision!==refs[i].bindingRevision||
       !Array.isArray(item.compare)||!item.fields||typeof item.fields!=='object'||Array.isArray(item.fields))
      throw Error('OUTPUT_BINDING_MISMATCH');
  });
  return JSON.parse(JSON.stringify(saved));
}

export function issue(item,row,port) {
  if(!row||row.id!==item.target||row.bindingRevision!==item.revision)return 'TARGET_SCOPE_DENIED · 核对授权与绑定版本';
  if(!Object.hasOwn(policies,item.mode)||!['FINAL_ONLY','UPDATES_AND_FINAL'].includes(item.stage))
    return 'OUTPUT_STAGE · 请选择发布方式和阶段';
  if(row.kind==='POINT'&&(item.mode!=='EVERY_RESULT'||item.stage!=='FINAL_ONLY'))
    return 'POINT_BINDING_MISMATCH · 点值仅允许每次定稿';
  if(typeof item.repeat!=='boolean'||(item.mode==='PERIODIC'
    ?!Number.isSafeInteger(item.periodMillis)||item.periodMillis<=0:item.periodMillis!==0||item.repeat))
    return 'OUTPUT_PERIOD_CONFIG · 请填写正整数毫秒';
  const names=Object.keys(row.fields);
  if(names.length!==Object.keys(item.fields).length||new Set(Object.values(item.fields)).size!==names.length||
    names.some(name=>!matches(port,row.fields[name]).some(f=>f.path===item.fields[name])))
    return 'OUTPUT_TARGET_FIELDS · 请逐项选择类型和单位相同的独立字段';
  if((item.mode==='ON_CHANGE')!==!!item.compare.length||new Set(item.compare).size!==item.compare.length||
    item.compare.some(name=>!names.includes(name)))return 'OUTPUT_COMPARE_FIELDS · 请选择比较字段';
  return '';
}

// C101 只接受目标与修订。其余为待宿主复核的编辑意图，不写入算子参数或冻结计划。
export function withTargets(editor,port,selections,directory,graph=null) {
  if(graph&&managedAlarm(graph,editor.scenarioPlan))throw Error('ALARM_TARGET_MISMATCH');
  if(selections.length>32||new Set(selections.map(item=>item.target)).size!==selections.length)
    throw Error('OUTPUT_DUPLICATE_BRANCH');
  const targets=selections.map(item=>{
    const message=issue(item,directory.find(t=>t.id===item.target),port);
    if(message)throw Error(message);
    return {id:item.target,bindingRevision:item.revision};
  });
  const {publicationPanel,...rest}=editor;
  const next={...rest,scenarioPlan:{...editor.scenarioPlan,targets}};
  if(targets.length)next.publicationPanel={nodeId:port.nodeId,portId:port.portId,
    selections:JSON.parse(JSON.stringify(selections))};
  return next;
}
