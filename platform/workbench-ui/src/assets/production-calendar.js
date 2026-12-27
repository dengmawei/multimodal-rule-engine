import {Temporal} from '@js-temporal/polyfill';
import {fields,label,millis,requireField,token} from './resource-fields.js';

export const views={SHIFT:'班次',PRODUCTION_DAY:'生产日',NATURAL_DAY:'自然日'};
export const zoned=(ms,zone)=>Temporal.Instant.fromEpochMilliseconds(Number(ms)).toZonedDateTimeISO(zone);
export const wall=(ms,zone)=>zoned(ms,zone).toPlainDateTime().toString().replace(/:00$/,'');
export const duration=row=>(Number(row.endMillis)-Number(row.startMillis))/3600000;

// 墙钟只用于编辑。回拨时让用户选合法偏移，跳时空洞不能平移到下一个有效时刻。
export function possibilities(value,zone){
  const time=Temporal.PlainDateTime.from(value);
  const early=time.toZonedDateTime(zone,{disambiguation:'earlier'});
  const late=time.toZonedDateTime(zone,{disambiguation:'later'});
  if(!early.toPlainDateTime().equals(time))return [];
  return early.equals(late)?[early]:[early,late];
}

export function boundary(value,zone,offset=null){
  const choices=possibilities(value,zone);
  requireField(choices.length,'/wall','NONEXISTENT_LOCAL_TIME');
  requireField(offset||choices.length===1,'/offset','AMBIGUOUS_LOCAL_TIME');
  const choice=offset?choices.find(item=>item.offset===offset):choices[0];
  requireField(choice,'/offset','INVALID_ZONE_OFFSET');
  requireField(!choice.microsecond&&!choice.nanosecond,'/wall','MILLISECOND_REQUIRED');
  return String(choice.epochMilliseconds);
}

function adjacent(previous,current,path){
  requireField(previous===current,path,previous<current?'CALENDAR_GAP':'CALENDAR_OVERLAP');
}

export function checkCalendar(calendar){
  fields(calendar,'formatVersion ref zoneId cutover days maintenance','/');
  const {zoneId,days,cutover,maintenance}=calendar;
  try{ zoned(0,zoneId); }catch{ requireField(false,'/zoneId','INVALID_ZONE'); }
  let cut;
  try{ cut=Temporal.PlainTime.from(cutover); }catch{ requireField(false,'/cutover','INVALID_TIME'); }
  requireField(Array.isArray(days)&&days.length,'/days','EMPTY_CALENDAR');
  let previousDate,previousEnd;
  for(const [i,day] of days.entries()){
    const path='/days/'+i;
    fields(day,'date replacement shifts',path);
    requireField(typeof day.replacement==='boolean',path+'/replacement');
    let date;
    try{ date=Temporal.PlainDate.from(day.date); }catch{ requireField(false,path+'/date','INVALID_TIME'); }
    requireField(day.date===date.toString()&&(!previousDate||previousDate.equals(date)),
      path+'/date','PRODUCTION_DATE_DISCONTINUITY');
    previousDate=date.add({days:1});
    const {shifts}=day;
    requireField(Array.isArray(shifts)&&shifts.length,path+'/shifts','EMPTY_PRODUCTION_DAY');
    const seen=new Set();
    for(const [j,shift] of shifts.entries()){
      const row=path+'/shifts/'+j;
      fields(shift,'code name kind startMillis endMillis',row);
      token(shift.code,row+'/code');
      label(shift.name,row+'/name');
      requireField(['SHIFT','UNSCHEDULED'].includes(shift.kind),row+'/kind');
      requireField(!seen.has(shift.code),row+'/code','DUPLICATE_SHIFT');
      seen.add(shift.code);
      const start=millis(shift.startMillis,row+'/startMillis');
      const end=millis(shift.endMillis,row+'/endMillis');
      requireField(end>start,row+'/endMillis','INVALID_SHIFT');
      if(previousEnd!=null)adjacent(previousEnd,start,row+'/startMillis');
      previousEnd=end;
    }

    const code=day.replacement?'INCOMPLETE_REPLACEMENT':'CUTOVER_MISMATCH';
    const local=value=>zoned(value,zoneId).toPlainDateTime();
    requireField(local(shifts[0].startMillis).equals(date.toPlainDateTime(cut)),path+'/shifts/0/startMillis',code);
    requireField(local(previousEnd).equals(previousDate.toPlainDateTime(cut)),
      path+'/shifts/'+(shifts.length-1)+'/endMillis',code);
  }
  requireField(Array.isArray(maintenance),'/maintenance');
  for(const [i,mark] of maintenance.entries()){
    const path='/maintenance/'+i;
    fields(mark,'startMillis endMillis',path);
    const start=millis(mark.startMillis,path+'/startMillis');
    const end=millis(mark.endMillis,path+'/endMillis');
    requireField(start<end,path+'/endMillis','INVALID_MAINTENANCE');
    requireField(start>=Number(days[0].shifts[0].startMillis),path+'/startMillis','MAINTENANCE_OUT_OF_RANGE');
    requireField(end<=previousEnd,path+'/endMillis','MAINTENANCE_OUT_OF_RANGE');
  }
}

export function interval(row,date,zone){
  const time=value=>{
    const local=zoned(value,zone);
    const clock=local.toPlainTime().toString().replace(/:00$/,'');
    const offset=possibilities(local.toPlainDateTime(),zone).length>1?local.offset:'';
    return (local.toPlainDate().toString()===date?'':'次日 ')+clock+offset;
  };
  return time(row.startMillis)+' – '+time(row.endMillis);
}

export function daySpan(day){
  return {startMillis:day.shifts[0].startMillis,endMillis:day.shifts.at(-1).endMillis};
}

// 生产日从日切开始，午夜仅作标线。长度始终用实际毫秒，避免夏令日画成固定 24 小时。
export function timeline(day,calendar){
  const {startMillis,endMillis}=daySpan(day);
  const start=Number(startMillis),end=Number(endMillis);
  const position=ms=>100*(ms-start)/(end-start);
  const span=row=>({left:position(Math.max(start,row.startMillis))+'%',
    width:(position(Math.min(end,row.endMillis))-position(Math.max(start,row.startMillis)))+'%'});
  const midnight=zoned(end-1,calendar.zoneId).startOfDay().epochMilliseconds;
  return {
    midnight:midnight>start?position(midnight)+'%':null,
    shifts:day.shifts.map(shift=>({...shift,style:span(shift),time:interval(shift,day.date,calendar.zoneId)})),
    marks:calendar.maintenance.filter(m=>m.startMillis<end&&m.endMillis>start).map(span)
  };
}

export function calendarDiff(before,after){
  const index=calendar=>new Map(calendar.days.map(day=>[day.date,day]));
  const old=index(before),next=index(after);
  const summary=day=>day&&[day.replacement,...day.shifts.map(s=>[s.code,s.name,s.kind,s.startMillis,s.endMillis])];
  const marks=calendar=>calendar.maintenance.map(m=>[m.startMillis,m.endMillis]);
  return {
    dates:[...new Set([...old.keys(),...next.keys()])].sort()
      .filter(date=>JSON.stringify(summary(old.get(date)))!==JSON.stringify(summary(next.get(date))))
      .map(date=>({date,before:old.get(date),after:next.get(date)})),
    zoneOrCutoverChanged:before.zoneId!==after.zoneId||before.cutover!==after.cutover,
    maintenanceChanged:JSON.stringify(marks(before))!==JSON.stringify(marks(after))
  };
}

// 预检旧版左侧与候选右侧，不能把同名班拼接。正式开放分支集合和切换决策归宿主。
export function crossings(before,after,instant){
  const hits=[];
  for(const [side,calendar,at] of [['原版',before,instant-1],['候选',after,instant]]){
    const contains=row=>Number(row.startMillis)<=at&&at<Number(row.endMillis);
    const day=calendar.days.find(d=>contains(daySpan(d)));
    const shift=day?.shifts.find(contains);
    const natural=zoned(at,calendar.zoneId).startOfDay();
    const spans={SHIFT:shift,PRODUCTION_DAY:day&&daySpan(day),NATURAL_DAY:{
      startMillis:natural.epochMilliseconds,endMillis:natural.add({days:1}).startOfDay().epochMilliseconds
    }};
    for(const [view,row] of Object.entries(spans)){
      if(!row||Number(side==='原版'?row.endMillis:row.startMillis)!==instant)
        hits.push({side,view,period:row?wall(row.startMillis,calendar.zoneId)+' 至 '+wall(row.endMillis,calendar.zoneId):'无覆盖'});
    }
  }
  return hits;
}
