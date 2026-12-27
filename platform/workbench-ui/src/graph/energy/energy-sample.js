import {checkTotal} from '../../assets/metering-scope.js';

// 仅供本地试算，表底已经由来源处理倍率。发布资源及正式计算结果不得套用样本值。
export const situations={
  missing:'缺交班表底',late:'08:06 接管交班表底',replacement:'换表缺旧表终值',
  normal:'准时交班',inFlight:'08:04 接管，08:06 计算'
};
export const meters=[
  {pointId:'M01',objects:['A','B','C'],includes:['M11','M12'],quantity:260},
  {pointId:'M11',objects:['A'],includes:[],quantity:160},
  {pointId:'M12',objects:['B'],includes:[],quantity:90}
];
const scope={
  formatVersion:1,ref:{spaceId:'sample',resourceId:'workshop',kind:'METERING_SCOPE',version:'1'},
  startMillis:'1768665600000',endMillis:'1768752000000',
  points:meters.map(({quantity,...point})=>({...point,direction:'IMPORT',unit:'kWh',
    multiplierOwner:'SOURCE',multiplier:'10',exhaustive:true}))
};

export function selectMeters(selected,situation){
  const points=meters.filter(m=>selected.includes(m.pointId));
  const target=points.flatMap(p=>p.objects);
  const total=situation==='replacement'&&selected.includes('M01')?null:
    points.reduce((sum,p)=>sum+p.quantity,0);
  try{
    checkTotal(scope,selected,target);
  }catch(error){
    if(error.code==='INCLUDED_METER'){
      const invalid=total==null?'':points.map(p=>p.quantity).join(' + ')+' = '+total+' kWh。';
      return {blocked:'已拦截。M01 覆盖 M11、M12，不能重复累计。'+invalid};
    }
    return {blocked:'请选择不重复的计量点。'};
  }
  return {branch:!selected.includes('M01'),total,objects:target};
}

export const clock=minute=>minute===1440?'次日 00:00':
  String(Math.floor(minute/60)).padStart(2,'0')+':'+String(minute%60).padStart(2,'0');
const span=(start,end)=>clock(start)+' – '+clock(end);

function sourceIntervals(situation){
  const replaced=situation==='replacement';
  const readings=[
    [0,920],[470,1000],
    ...(!replaced&&situation!=='missing'?[[480,1006]]:[]),
    [490,replaced?20:1020],[960,replaced?120:1120],[1440,replaced?180:1180]
  ];
  return readings.slice(1).map(([end,right],index)=>{
    const [start,left]=readings[index];
    const amount=replaced&&start===470?null:right-left;
    const accepted=end===480?({late:486,inFlight:484}[situation]??end):end;
    return {id:'M01-'+start+'-'+end,start,end,left,right,amount,accepted,range:span(start,end)};
  });
}

// 原区间只入账一次。班次只保存交集缺口及引用，独立日报直接从同日原段核对。
export function shiftReview(situation,wait){
  if(!Object.hasOwn(situations,situation)||![5,15].includes(wait))throw new RangeError('不支持的交班样本');
  const source=sourceIntervals(situation);
  const shifts=['一班','二班','三班'].map((name,i)=>{
    const start=i*480,end=start+480;
    return {name,start,end,range:span(start,end),cutoff:end+(i===0?wait:5),assigned:0,confirmed:0,gap:null};
  });
  const details=[];
  let dayConfirmed=0,dayMinutes=0;
  for(const item of source){
    if(item.amount!==null){
      dayConfirmed+=item.amount;
      dayMinutes+=item.end-item.start;
    }
    const affected=shifts.filter(row=>row.start<item.end&&item.start<row.end);
    const row=affected[0];
    // 接管时刻决定截止资格，计算排队不会把截止前的依据变成迟到。
    const reason=item.amount===null?'终值未知':affected.length>1?'未分配':
      item.accepted>row.cutoff?'截止后确认':null;
    if(!reason){
      row.assigned+=item.end-item.start;
      row.confirmed+=item.amount;
      continue;
    }

    details.push({...item,reason,affected:affected.map(r=>r.name)});
    for(const shift of affected){
      const start=Math.max(item.start,shift.start),end=Math.min(item.end,shift.end);
      shift.gap={id:item.id,reason,range:span(start,end),minutes:end-start};
    }
  }
  const rows=shifts.map(row=>({...row,complete:row.assigned===row.end-row.start?row.confirmed:null}));
  const confirmed=rows.reduce((sum,r)=>sum+r.confirmed,0);
  const dayComplete=dayMinutes===1440?dayConfirmed:null;
  const known=details.filter(item=>item.amount!==null);
  const reconciled=dayComplete!==null&&confirmed+known.reduce((sum,item)=>sum+item.amount,0)===dayComplete;
  return {rows,source,details,confirmed,dayConfirmed,dayComplete,dayMinutes,reconciled};
}

// 半小时固定输入的分钟数与 kW·min 均为整数。前值过期后保留空档，窗尾功率仅供下一窗使用。
export function pumpReview(validMinutes){
  if(![10,15].includes(validMinutes))throw new RangeError('不支持的有效期');
  const readings=[[0,1000,60],[5,1005,90],[15,1020,30],[30,1027.5,45]];
  const segments=readings.slice(1).map(([end,right],i)=>{
    const [start,left,power]=readings[i];
    const covered=Math.min(end-start,validMinutes);
    return {start,end,range:span(start+600,end+600),left,right,power,covered,
      meter:right-left,integral:power*covered/60};
  });
  const sum=key=>segments.reduce((n,row)=>n+row[key],0);
  const minutes=sum('covered'),confirmed=sum('integral'),meter=sum('meter');
  const complete=minutes===30?confirmed:null;
  return {segments,minutes,confirmed,complete,meter,difference:complete==null?null:complete-meter};
}
