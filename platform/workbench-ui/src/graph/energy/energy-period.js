import {checkTotal} from '../../assets/metering-scope.js';
import {message} from '../../assets/resource-errors.js';
import {daySpan,zoned,wall} from '../../assets/production-calendar.js';

// 三个视图各自选择完整周期。跨午夜的班次按生产日期定位，检修标记不扣除实际耗电时长。
export function periodPreview(calendar,date,view){
  const day=calendar.days.find(d=>d.date===date);
  const zone=calendar.zoneId;
  const label=ms=>wall(ms,zone).replace('T',' ');
  let periods=day.shifts;
  if(view==='PRODUCTION_DAY')periods=[{name:'生产日',...daySpan(day)}];
  if(view==='NATURAL_DAY'){
    const start=zoned(daySpan(day).startMillis,zone).startOfDay();
    periods=[{name:'自然日',startMillis:start.epochMilliseconds,
      endMillis:start.add({days:1}).startOfDay().epochMilliseconds}];
  }

  const first=Number(daySpan(calendar.days[0]).startMillis);
  const last=Number(daySpan(calendar.days.at(-1)).endMillis);
  return periods.map(row=>{
    const start=Number(row.startMillis),end=Number(row.endMillis);
    return {name:row.name,unscheduled:row.kind==='UNSCHEDULED',
      start,end,range:label(start)+' – '+label(end),minutes:(end-start)/60000,
      covered:first<=start&&end<=last,
      maintenance:calendar.maintenance.filter(m=>Number(m.startMillis)<end&&Number(m.endMillis)>start)
        .map(m=>label(Math.max(start,Number(m.startMillis)))+' – '+label(Math.min(end,Number(m.endMillis))))};
  });
}

export function coverageError(scope,selected,target,periods){
  if(!periods.length||periods.some(p=>!p.covered))return '日历未覆盖完整周期，请补齐同版日历。';
  if(periods.some(p=>p.start<Number(scope.startMillis)||p.end>Number(scope.endMillis)))
    return '计量范围的有效期未覆盖完整周期。';
  try{
    checkTotal(scope,selected,target);
  }catch(error){
    return message(error);
  }
  const first=scope.points.find(point=>point.pointId===selected[0]);
  return first.unit==='kWh'?'':'请选择 kWh 计量点，不自动换算单位。';
}
