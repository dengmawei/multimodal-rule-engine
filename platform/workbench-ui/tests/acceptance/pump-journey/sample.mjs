import {readFileSync} from 'node:fs';
import {pumps} from '../../fixtures/pressure-batch.mjs';

// 复用百泵名册。诊断样本缺入口，不能改写 v1 缺出口的原始数据或混用其位置号。
export function directorySample(mode) {
  if (!['local','hybrid'].includes(mode)) throw new Error('来源类型不明');
  const {data}=pumps();
  const stream=JSON.parse(readFileSync(new URL(
    '../../../../contract-json/src/test/resources/source-catalog/v1/'+mode+'/stream.json',import.meta.url)));
  const points=[];
  data.groups.forEach((g,i)=>g.groupId=['GA20','GB20'][i]);
  data.directoryRevision='9';
  for (const asset of data.assets) {
    const deviceId='D'+asset.assetId.slice(1);
    for (const point of asset.points) {
      const code=point.pointCode;
      const direct=code==='delta';
      const fieldPath=direct?'properties.delta':stream.fields.find(f=>f.pointCode===code).fieldPath;
      const source={deviceId,fieldPath,acquisitionPointId:deviceId+'.'+code};
      if (deviceId==='D061') points.push(source);
      point.binding=deviceId==='D061' && code==='inlet' ? null : {
        ...source,bindingRevision:'1',stream:direct?{...stream.ref,streamId:'pump-direct'}:stream.ref
      };
    }
  }
  return {data,catalog:{stream,points,nextAfter:null}};
}

export const at=ms=>new Date(Date.UTC(2026,11,22,2,0,0,ms)).toISOString();

// 以百分之一 MPa 计算同泵差值。U 的范围来自已确认方案，V 的分母来自原机组。
export function pressureFrames(data,scope) {
  const producers=new Set(scope.members.map(m=>m.id));
  if (producers.size!==99 || scope.members.length!==99 || producers.has('P062')) {
    throw new Error('生产范围必须覆盖 99 台计算泵且排除直报泵');
  }
  const readings=new Map();
  function update(id,time,inlet,outlet) {
    if (!producers.has(id)) throw new Error('生产范围外写入 '+id);
    readings.set(id,{time,value:outlet-inlet});
  }
  update('P061',0,50,120);
  for (const {assetId,points} of data.assets) {
    if (assetId==='P062') {
      if (!points.some(p=>p.pointCode==='delta' && p.binding?.acquisitionPointId==='D062.delta')) {
        throw new Error('缺少 P062 直报来源');
      }
      readings.set(assetId,{time:12000,value:80});
    }
    else if (assetId!=='P061') update(assetId,12000,40,120);
  }
  return [14999,15000,16000].map(ms=>{
    if (ms===16000) update('P061',ms,80,120);
    return data.groups.map(({groupId,members:ids})=>{
      const members=ids.map(assetId=>{
        const {time,value}=readings.get(assetId);
        const state=ms-time>=15000?'EXPIRED':time===16000?'RECOVERED':'VALID';
        return {assetId,lastValidAt:at(time),state,value};
      });
      const valid=members.filter(m=>m.state!=='EXPIRED');
      const mean=valid.length===ids.length?valid.reduce((sum,m)=>sum+m.value,0)/ids.length/100:null;
      return {ms,groupId,members,mean};
    });
  });
}
