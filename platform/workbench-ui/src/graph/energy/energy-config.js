import {configForPage} from '../configuration-wire.js';
import {validAttachment} from '../scenario-plan.js';
import {checkTotal} from '../../assets/metering-scope.js';
import {calendarKind,scopeKind,meteringResources} from '../../assets/metering-resources.js';
import {requireField} from '../../assets/resource-fields.js';
import {canonicalWireValue,identity,revision} from '../../preview/wire-values.js';

const report='gewu.industrial.interval-report';
const operators={
  METER:{delta:'gewu.industrial.meter-delta',shift:report,day:report},
  POWER:{integral:'gewu.industrial.power-integral'}
};
export const names={source:'工作台来源',delta:'表计差值',shift:'班报',day:'自然日报',integral:'功率积分'};
export const labels={maxGapMillis:'最大可比间隔',shiftWait:'班报截止延迟',dayWait:'日报截止延迟',
  periodMillis:'固定周期',offsetMillis:'纪元偏移',validForMillis:'采样有效期'};

// 只认当前预检的单一主路径。成员、计量角色及日历由宿主授权，页面不能用选点意图补齐缺失证明。
export function energyBinding(panel){
  const {base,scope,scenario,graph,analysis}=panel;
  if(!scope||scenario?.status!=='PRECHECKED'||analysis?.status!=='PARTIAL'||analysis.plan!=null)return null;
  const {selection,calendar}=scope;
  const meter=selection.kind==='METER',types=operators[selection.kind];
  const {members,points,periods,clocks}=scenario;
  if(!types||scenario.kind!==selection.kind||scope.editSequence!==scenario.editSequence||
      scope.groupRevision!==scenario.groupRevision||selection.groupId!==scenario.groupId||
      scope.bindingDigest!==scenario.bindingDigest||!scenario.fingerprint||
      !Array.isArray(members)||!Array.isArray(points)||!members.length||members.length!==points.length||new Set(members).size!==members.length||
      new Set(points.map(p=>p?.member)).size!==members.length||
      new Set(points.map(p=>p?.businessPointId)).size!==members.length)return null;
  const roster=new Set(members);
  if(points.some(p=>!p||!roster.has(p.member)||p.stream?.spaceId!==base.space||
      p.unit!==(meter?'kWh':'kW')||p.role!==(meter?'reading':'power')))return null;
  const attached=validAttachment(selection.kind,graph,scope);
  if(!attached&&(graph.nodes.length!==Object.keys(types).length||graph.terminals?.length))return null;
  const configs={};
  try{
    for(const node of graph.nodes){
      const id=node.nodeId;
      const resolved=analysis.nodes?.find(n=>n.nodeId===id);
      if(!resolved||resolved.packageDigest!==node.packageDigest||resolved.catalogGeneration!==node.catalogGeneration||
          !resolved.validationAttempt)return null;
      // 来源包同样需要本次解析证明，但其配置归工作台，不参与计量业务参数编辑。
      if(attached&&id==='source')continue;
      if(!Object.hasOwn(types,id)||node.operatorType!==types[id]||configs[id]||
          clocks?.[id]!==(types[id]===report?'RUNTIME_CLOCK':'EVENT_TIME'))return null;
      const c=configForPage(node.configJson);
      if(c.direction!=='IMPORT'||c.field!==(meter?'reading':'power'))return null;
      configs[id]=c;
    }
    if(!meter){
      if(attached&&canonicalWireValue(scope.targets)!==canonicalWireValue(scenario.targets))return null;
      if(calendar!==null||scenario.calendar!==null||selection.scopeId!==null||selection.scopeVersion!==null||
          graph.edges.length!==(attached?1:0)||periods?.length!==0)return null;
      return configs;
    }

    identity(selection.scopeId);
    revision(selection.scopeVersion);
    identity(calendar.resourceId);
    revision(calendar.publishedVersion);
    if(calendar.spaceId!==base.space||calendar.origin!=='ASSET_INHERITED'||
        canonicalWireValue(calendar)!==canonicalWireValue(scenario.calendar)||
        !periods?.length||graph.edges.length!==(attached?3:2)||configs.delta.multiplierOwner!=='SOURCE')return null;
    for(const [id,c] of Object.entries(configs)){
      if(c.spaceId!==base.space||c.scopeId!==selection.scopeId||c.scopeVersion!==selection.scopeVersion||
          c.unit!=='kWh')return null;
      if(id==='delta')continue;
      if(c.calendarId!==calendar.resourceId||c.calendarVersion!==calendar.publishedVersion||
          c.view!==(id==='shift'?'SHIFT':'NATURAL_DAY')||c.policy!=='TIMELY')return null;
      if(!graph.edges.some(e=>e.from.nodeId==='delta'&&e.from.portId==='out'&&e.to.nodeId===id&&e.to.portId==='in'))
        return null;
    }
    return configs;
  }catch{return null;}
}

// 图中的配置串是唯一参数来源。提交差量时保持倍率、模数原文和不属于当前节点的配置。
export function fieldsFor(id,configs){
  if(id==='integral'){
    const {periodMillis,offsetMillis,validForMillis}=configs.integral;
    return {periodMillis,offsetMillis,validForMillis};
  }
  if(id==='delta'){
    const {maxGapMillis,modulus,continuity}=configs.delta;
    return {maxGapMillis,modulus,continuity};
  }
  return {shiftWait:configs.shift.delayMillis,dayWait:configs.day.delayMillis};
}

export function validateFields(values){
  for(const [key,value] of Object.entries(values)){
    if(!Object.hasOwn(labels,key))continue;
    const min=['offsetMillis','shiftWait','dayWait'].includes(key)?0:1;
    if(!Number.isSafeInteger(value)||value<min||value>86400000)
      return {key,message:labels[key]+'须为 '+min+' 至 86400000 的整数毫秒'};
  }
  if(values.offsetMillis>=values.periodMillis)return {key:'offsetMillis',message:'纪元偏移必须小于固定周期'};
  if('modulus' in values&&values.modulus!=='NONE'&&
    (!/^[0-9]{1,24}(\.[0-9]{1,6})?$/.test(values.modulus)||!/[1-9]/.test(values.modulus)))
    return {key:'modulus',message:'原始模数须为正数，最多 24 位整数、6 位小数，或 NONE'};
  return null;
}

// 与工作台按 GROUP 固定同一对引用。核对全部生产日，不能只验证选中日或偷偷使用当前默认版。
export async function boundCoverage(api,{selection,calendar},scenario,signal){
  const service=meteringResources(api,{kind:'GROUP',id:selection.groupId},signal);
  const range=await service.read({spaceId:api.space,kind:scopeKind,
    resourceId:selection.scopeId,version:selection.scopeVersion});
  signal?.throwIfAborted();
  const published=await service.read({spaceId:api.space,kind:calendarKind,
    resourceId:calendar.resourceId,version:calendar.publishedVersion});
  const shifts=published.days.flatMap(day=>day.shifts.map((s,index)=>({...s,periodId:day.date+'.'+index})));
  requireField(shifts.length===scenario.periods.length&&shifts.every((row,i)=>
    row.periodId===scenario.periods[i].periodId&&
    row.startMillis===String(scenario.periods[i].startMillis)&&row.endMillis===String(scenario.periods[i].endMillis)),
    '/days','RESOURCE_VERSION_MISMATCH');
  requireField(Number(range.startMillis)<=Number(shifts[0].startMillis)&&
    Number(range.endMillis)>=Number(shifts.at(-1).endMillis),'/startMillis','COVERAGE_MISMATCH');
  const ids=scenario.points.map(p=>p.businessPointId);
  checkTotal(range,ids,scenario.members);
  const selected=new Set(ids);
  const points=range.points.filter(p=>selected.has(p.pointId));
  requireField(points.every(p=>p.direction==='IMPORT'&&p.unit==='kWh'&&p.multiplierOwner==='SOURCE'),
    '/points','METER_SCOPE_INCOMPATIBLE');
  return {published,points};
}
