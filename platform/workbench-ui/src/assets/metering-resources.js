import {revision} from '../preview/wire-values.js';
import {checkCalendar} from './production-calendar.js';
import {checkScope,multiplierKey} from './metering-scope.js';
import {fields,label,requireField,token} from './resource-fields.js';

export const calendarKind='PRODUCTION_CALENDAR';
export const scopeKind='METERING_SCOPE';
export const statusNames={NOT_STARTED:'尚未生效',AVAILABLE:'可用',EXPIRING:'即将到期，请补充班表或计量范围',EXPIRED:'已到期，仅供历史核对'};
export const origins={ASSET_INHERITED:'资产继承',RULE_SPECIFIED:'规则指定'};
export const sameRef=(a,b)=>!!a&&!!b&&['spaceId','kind','resourceId','version'].every(key=>a[key]===b[key]);

function checkRef(ref,space){
  fields(ref,'spaceId kind resourceId version','/ref');
  requireField(ref.spaceId===space,'/ref/spaceId','SPACE_MISMATCH');
  requireField([calendarKind,scopeKind].includes(ref.kind),'/ref/kind');
  token(ref.resourceId,'/ref/resourceId');
  try{revision(ref.version);}catch{requireField(false,'/ref/version','INVALID_VERSION');}
}

// 仅投影工作台 v2 的引用。来源位置、原图修订与授权由资产侧解析，不能从页面回传。
export function calendarReference(ref,origin){
  requireField(ref.kind===calendarKind&&Object.hasOwn(origins,origin),'/calendar');
  return {spaceId:ref.spaceId,resourceId:ref.resourceId,publishedVersion:ref.version,origin};
}

export function readResource(value,expected){
  requireField(value,'/ref/version',expected.kind===calendarKind?'CALENDAR_VERSION_MISSING':'METERING_VERSION_MISSING');
  requireField(value.formatVersion===1,'/formatVersion');
  checkRef(value.ref,expected.spaceId);
  requireField(sameRef(value.ref,expected),'/ref','RESOURCE_VERSION_MISMATCH');
  if(expected.kind===calendarKind)checkCalendar(value);
  else checkScope(value);
  return value;
}

export function checkIndex(data,space,target){
  fields(data,'spaceId target directoryRevision canPublish canSetDefault calendar sourceLabel localDefault resources','/');
  requireField(data.spaceId===space,'/spaceId','SPACE_MISMATCH');
  requireField(data.target.kind===target.kind&&data.target.id===target.id,'/target');
  revision(data.directoryRevision);
  requireField(typeof data.canPublish==='boolean'&&typeof data.canSetDefault==='boolean','/');
  const seen=new Set();
  requireField(Array.isArray(data.resources),'/resources');
  for(const item of data.resources){
    checkRef(item.ref,space);
    const key=[item.ref.kind,item.ref.resourceId,item.ref.version].join('/');
    requireField(!seen.has(key),'/resources');
    seen.add(key);
    label(item.name,'/name');
    requireField(Object.hasOwn(statusNames,item.status)&&Array.isArray(item.affected),'/resources');
    for(const use of item.affected){
      token(use.graphId,'/graphId');
      revision(use.graphRevision);
      token(use.nodeId,'/nodeId');
    }
  }
  if(data.localDefault!==null){
    checkRef(data.localDefault,space);
    requireField(data.localDefault.kind===calendarKind,'/localDefault');
  }
  if(data.calendar!==null){
    const calendar=data.calendar;
    fields(calendar,'spaceId resourceId publishedVersion origin','/calendar');
    requireField(calendar.spaceId===space,'/calendar/spaceId','SPACE_MISMATCH');
    requireField(Object.hasOwn(origins,calendar.origin),'/calendar/origin');
    revision(calendar.publishedVersion);
    label(data.sourceLabel,'/sourceLabel');
    requireField(data.resources.some(({ref})=>ref.kind===calendarKind&&ref.resourceId===calendar.resourceId&&
      ref.version===calendar.publishedVersion),'/calendar/publishedVersion','CALENDAR_VERSION_MISSING');
  }
  return data;
}

// 同源宿主适配集中在这里。仅显式打开资产时读取，旧宿主缺路由时保持未知，禁止降级到样本。
export function meteringResources(api,target,signal){
  token(target.id,'/target/id');
  requireField(['ASSET','GROUP'].includes(target.kind),'/target/kind');
  const base=api.base+'/metering/'+target.kind+'/'+target.id;
  const get=path=>api.client.call(path,'GET',null,signal);
  const post=(action,body)=>api.client.call(base+'/'+action,'POST',body);
  return {
    index:async()=>checkIndex(await get(base),api.space,target),
    async read(ref){
      checkRef(ref,api.space);
      const path=[base,ref.kind,ref.resourceId,ref.version].join('/');
      return readResource(await get(path),ref);
    },
    publish(name,resource){
      label(name,'/name');
      checkRef(resource.ref,api.space);
      readResource(resource,resource.ref);
      return post('publish',{name,resource});
    },
    setDefault(expectedRevision,ref){
      revision(expectedRevision);
      if(ref)checkRef(ref,api.space);
      return post('default',{expectedRevision,calendar:ref?calendarReference(ref,'ASSET_INHERITED'):null});
    }
  };
}

// 集合的顺序由服务端决定，班次顺序和倍率的数值、标度必须一致。
export function sameBody(expected,actual){
  const ordered=(key,value)=>{
    if(key==='multiplier')return multiplierKey(value);
    if(['objects','includes'].includes(key))return [...value].sort();
    if(!value||typeof value!=='object'||Array.isArray(value))return value;
    return Object.fromEntries(Object.keys(value).sort().map(k=>[k,value[k]]));
  };
  return JSON.stringify(expected,ordered)===JSON.stringify(actual,ordered);
}
