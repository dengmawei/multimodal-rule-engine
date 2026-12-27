import {configForPage} from '../configuration-wire.js';
import {positive} from './window-config.js';

// 只读取独立的双泵演算样本。样本设备不等于已授权机组成员，不向图中写入读数、权限或进度。
export function localExample(raw,binding){
  const data=configForPage(raw);
  const ms=value=>Number.isSafeInteger(value*1000)&&typeof value==='number'?value*1000:NaN;
  const requireValue=ok=>{if(!ok)throw new Error('INVALID_WINDOW_SAMPLE');};
  const duration=ms(data.params.width),ttl=ms(data.params.ttl);
  requireValue(data.kind==='window'&&data.version==='v2'&&binding.fieldPath==='temperature'&&binding.unit==='℃'
    &&['unit-temperature-on-time','unit-temperature-late-reading'].includes(data.case)
    &&positive(duration)&&positive(ttl)&&Array.isArray(data.actions));
  const readings=[],ids=new Set(),devices=new Set();
  const boundaries={};
  let previous=0,received=0;
  for(const row of data.actions){
    const at=ms(row.at);
    requireValue(positive(row.order)&&row.order>previous&&Number.isSafeInteger(at)&&at>=received);
    previous=row.order;
    received=at;
    if(row.id){
      const deviceId=row.local[0];
      requireValue(typeof deviceId==='string'&&deviceId&&typeof row.id==='string'&&!ids.has(row.id)
        &&Number.isSafeInteger(ms(row.sample))&&Number.isFinite(row.fields.temperature));
      ids.add(row.id);
      devices.add(deviceId);
      readings.push({seq:row.order,eventId:row.id,deviceId,value:row.fields.temperature,
        sampledAtMillis:ms(row.sample),takenAtMillis:at});
    }else if(row.action==='deadline'||row.action==='progress'){
      const timely=row.action==='deadline';
      const policy=timely?'TIMELY':'STRICT';
      requireValue(!boundaries[policy]&&row.branch===(timely?'timely':'complete')
        &&ms(timely?row.end:row.through)===duration&&at>=duration);
      boundaries[policy]={markerSeq:row.order,recordedAtMillis:at,completedAtMillis:at,
        [timely?'cutoffMillis':'trustedThroughMillis']:duration};
    }else requireValue(['send','lookup'].includes(row.action));
  }
  requireValue(devices.size===2&&boundaries.TIMELY&&boundaries.STRICT);
  const steps=[...new Set(data.actions.filter(row=>row.id||['deadline','progress'].includes(row.action))
    .map(row=>ms(row.at)).filter(at=>at>=duration))];
  return {version:data.case+'.v2',title:data.case,steps,readings,boundaries,
    startMillis:0,endMillis:duration,observationStartMillis:0,fieldPath:binding.fieldPath,unit:binding.unit,
    inputs:[...devices].map(deviceId=>({deviceId,validityMillis:ttl}))};
}
