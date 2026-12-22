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
  }
};

export function pressureStream(mode, spaceId, sourceInstanceId) {
  const {keys, parserRevision} = examples[mode];
  return {
    formatVersion:1,
    ref:{spaceId, sourceInstanceId, streamId:'pump-pressure', streamRevision:'1', parserRevision},
    fields:keys.map((key, i) => ({
      fieldPath:'properties.' + key, pointCode:i ? 'outlet' : 'inlet',
      type:{kind:'primitive', data:'FLOAT64'}, unit:'MPa'
    }))
  };
}

export function trial(mode, json) {
  const stream = pressureStream(mode, 'plant-a', examples[mode].instance);
  const result = inspectJson(json, pointFields(stream.fields));
  if (result.error) return {error:result.error};
  if (!result.rawJson) return {error:'请只保留声明过的压力字段'};
  return result;
}
