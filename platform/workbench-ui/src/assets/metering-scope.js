import {fields,label,millis,requireField,token} from './resource-fields.js';

export const directions={IMPORT:'输入',EXPORT:'输出',NET:'净值'};
export const owners={SOURCE:'来源已处理',RULE:'规则处理一次'};
export function emptyPoint(){
  return {pointId:'',direction:'IMPORT',unit:'',multiplierOwner:'SOURCE',multiplier:'1',
    objects:[],includes:[],exhaustive:false};
}

function distinct(ids,path){
  requireField(Array.isArray(ids)&&new Set(ids).size===ids.length,path);
  ids.forEach(id=>token(id,path));
}

// Java BigDecimal 回写小倍率时可使用科学计数法。用无标度整数与标度核对，不经浮点转换。
export function multiplierKey(value){
  const match=typeof value==='string'&&/^(\d+)(?:\.(\d+))?(?:[Ee]([+-]?\d{1,10}))?$/.exec(value);
  if(!match)return null;
  const [,whole,fraction='',exponent='0']=match;
  const digits=(whole+fraction).replace(/^0+/,'');
  const scale=fraction.length-Number(exponent);
  if(!digits||scale< -2147483648||scale>2147483647||Math.abs(Number(exponent))>2147483647)return null;
  return digits+'@'+scale;
}

export function checkScope(scope){
  fields(scope,'formatVersion ref startMillis endMillis points','/');
  requireField(millis(scope.startMillis,'/startMillis')<millis(scope.endMillis,'/endMillis'),'/endMillis','INVALID_RANGE');
  const {points}=scope;
  requireField(Array.isArray(points)&&points.length,'/points','EMPTY_SCOPE');
  const byId=new Map(),parents=new Map();
  for(const [i,point] of points.entries()){
    const path='/points/'+i;
    fields(point,'pointId direction unit multiplierOwner multiplier objects exhaustive includes',path);
    token(point.pointId,path+'/pointId');
    requireField(!byId.has(point.pointId),path+'/pointId','DUPLICATE_METER');
    byId.set(point.pointId,point);
    requireField(Object.hasOwn(directions,point.direction),path+'/direction');
    label(point.unit,path+'/unit');
    requireField(Object.hasOwn(owners,point.multiplierOwner),path+'/multiplierOwner');
    requireField(multiplierKey(point.multiplier),path+'/multiplier','INVALID_MULTIPLIER');
    requireField(typeof point.exhaustive==='boolean',path+'/exhaustive');
    distinct(point.objects,path+'/objects');
    requireField(point.objects.length,path+'/objects','EMPTY_COVERAGE');
    distinct(point.includes,path+'/includes');
    for(const id of point.includes)parents.set(id,(parents.get(id)??0)+1);
  }

  const roots=[];
  for(const [i,point] of points.entries()){
    if(!parents.has(point.pointId))roots.push(point);
    const covers=new Set(point.objects);
    for(const id of point.includes){
      const path='/points/'+i+'/includes';
      requireField(byId.has(id),path,'UNKNOWN_METER');
      requireField(byId.get(id).objects.every(obj=>covers.has(obj)),path,'INCONSISTENT_COVERAGE');
    }
  }
  for(const parent of roots){
    for(const id of parent.includes){
      parents.set(id,parents.get(id)-1);
      if(!parents.get(id))roots.push(byId.get(id));
    }
  }
  requireField(roots.length===points.length,'/points','METER_INCLUSION_CYCLE');
  return byId;
}

// 目标由业务独立选择。即使中间表未入选，仍需沿包含关系检查是否重复计量。
export function checkTotal(scope,selected,target){
  const byId=checkScope(scope);
  const ids=new Set(),covered=new Set(),seen=new Set();
  requireField(selected.length,'/selected','EMPTY_SELECTION');
  for(const [i,id] of selected.entries()){
    requireField(byId.has(id),'/selected/'+i,'UNKNOWN_METER');
    requireField(!ids.has(id),'/selected/'+i,'DUPLICATE_METER');
    ids.add(id);
  }
  const first=byId.get(selected[0]);
  for(const [i,id] of selected.entries()){
    const point=byId.get(id),path='/selected/'+i;
    const children=[...point.includes];
    for(const child of children){
      requireField(!ids.has(child),path,'INCLUDED_METER');
      if(!seen.has(child))children.push(...byId.get(child).includes);
      seen.add(child);
    }
    requireField(first.direction===point.direction,path,'DIRECTION_MISMATCH');
    requireField(first.unit===point.unit,path,'UNIT_MISMATCH');
    requireField(point.exhaustive&&point.objects.every(o=>!covered.has(o)),path,'UNPROVEN_ADDITIVITY');
    point.objects.forEach(o=>covered.add(o));
  }
  requireField(covered.size===new Set(target).size&&target.every(o=>covered.has(o)),'/target','COVERAGE_MISMATCH');
}
