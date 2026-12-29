// 仅供受控页面和脚本投影测试。目录受理、签发及报告由工作台发行包专项独立验证。
export function meterScript(points){
  const steps=[],expected=[];
  const end=86400000;
  for(const i of [0,1]){
    const at=i*1800000;
    for(const point of points){
      const event=JSON.stringify({timestamp:at,deviceId:point.deviceId,properties:{
        reading:100+i,sampleId:'s'+i,previousSample:i?'s0':'',meter:'m1',rollovers:'0'}});
      steps.push({atMillis:at,kind:'DATA',event,source:point.businessPointId,throughMillis:null,receivedMillis:at});
    }
  }
  for(const {businessPointId:point} of points){
    steps.push({atMillis:end+1,kind:'PROGRESS',source:point,throughMillis:end,receivedMillis:null,event:null});
    for(const [stage,view] of [['shift','SHIFT'],['day','NATURAL_DAY']]){
      steps.push({atMillis:end+1,kind:'CUTOFF',source:stage+':'+point,throughMillis:end,receivedMillis:null,event:null});
      expected.push({atMillis:end,value:[view,point,0,end,'PARTIAL',1,'UNAVAILABLE'].join('|')});
    }
  }
  return {sampleVersion:'sample',clockScriptId:'clock',expectationId:'expected',expectedThrough:end,steps,expected};
}
