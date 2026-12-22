import {inspectJson} from './sample.js';
import {pointFields} from './stream.js';

// 两种目录的点码相同，字段路径由来源方决定。示例身份仅用于核对合成样本。
export const examples = {
  local: {
    name:'独立来源', instance:'kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ', parserRevision:'1',
    keys:['inlet','outlet'],
    json:'{"deviceId":"D001","timestamp":1767225600000,"properties":{"inlet":0.40,"outlet":1.10}}'
  },
  hybrid: {
    name:'混合来源', instance:'kafka.gateway.BBBBBBBBBBBBBBBBBBBBBQ', parserRevision:'2',
    keys:['p_in','p_out'],
    json:'{"timestamp":1767225600000,"deviceId":"D001","properties":{"p_out":1.38,"p_in":0.50}}'
  },
  single: {
    name:'单点 JSON', instance:'kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ', parserRevision:'3',
    keys:['inlet'],
    layout:{devicePointer:'/device', timestampPointer:'/time', pointCodePointer:'/point',
      valuePointers:{inlet:'/value'}},
    json:'{"device":"D001","time":1767225600000,"point":"inlet","value":0.40}'
  },
  multi: {
    name:'多点 JSON', instance:'kafka.gateway.BBBBBBBBBBBBBBBBBBBBBQ', parserRevision:'4',
    keys:['p_in','p_out'],
    layout:{devicePointer:'/header/device', timestampPointer:'/header/time',
      valuePointers:{inlet:'/data/p_in', outlet:'/data/p_out'}},
    json:'{"header":{"device":"D001","time":1767225600000},"data":{"p_out":1.38,"p_in":0.50}}'
  }
};

export function pressureStream(mode, spaceId, sourceInstanceId) {
  const {keys, parserRevision, layout} = examples[mode];
  return {
    formatVersion:layout ? 2 : 1,
    ...(layout ? {layout:structuredClone(layout)} : {}),
    ref:{spaceId, sourceInstanceId, streamId:'pump-pressure', streamRevision:'1', parserRevision},
    fields:keys.map((key, i) => ({
      fieldPath:'properties.' + key, pointCode:i ? 'outlet' : 'inlet',
      type:{kind:'primitive', data:'FLOAT64'}, unit:'MPa'
    }))
  };
}

export function trial(mode, json) {
  const stream = pressureStream(mode, 'plant-a', examples[mode].instance);
  const result = inspectJson(json, pointFields(stream.fields), '', stream.layout);
  if (result.error) return {error:result.error};
  if (!stream.layout && !result.rawJson) return {error:'请只保留声明过的压力字段'};
  return result;
}
