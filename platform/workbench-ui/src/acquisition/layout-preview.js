import {canonicalWireValue} from '../preview/wire-values.js';
import {check, pointFields, position, sameStream, streamRef} from './stream.js';
import {inspectJson} from './sample.js';

/** v2 仅开放内置压力布局的只读采样。拒绝位置由服务决定，成功时还须核对原文和逐点回执。 */
export function previewLayout(api, origin, settings, signal) {
  const {stream, partition, start, limit} = settings;
  check(stream.formatVersion === 2 && streamRef(stream.ref, api.space).sourceInstanceId === origin.sourceInstanceId);
  check(origin.partitions.includes(partition) && Number.isInteger(limit) && limit >= 1 && limit <= 32);
  const body = {topic:origin.topic, stream, partition, position:position(start), limit};
  const fields = pointFields(stream.fields);
  const {devicePointer, timestampPointer, pointCodePointer, valuePointers} = stream.layout;
  const allowed = [devicePointer, timestampPointer, pointCodePointer, ...Object.values(valuePointers)];

  const request = api.client.call(api.base + '/preview', 'POST', body, signal, {timeoutMillis:30000});
  return api.client.checked(request, response => {
    check(canonicalWireValue(response.stream) === canonicalWireValue(stream));
    check(Array.isArray(response.samples) && response.samples.length <= limit);
    let last = BigInt(start) - 1n;
    return response.samples.map(row => {
      const offset = BigInt(position(row.position));
      check(row.partition === partition && offset > last && Array.isArray(row.readings));
      last = offset;
      const location = {partition, position:row.position};
      check(typeof row.rawJson === 'string');
      if (row.pointer != null) {
        check(row.readings.length === 0 && typeof row.pointer === 'string' && row.pointer.startsWith('/'));
        const path = allowed.includes(row.pointer) ? row.pointer : '/';
        return {...location, error:'解析失败 · ' + path, values:null, rawJson:'', deviceId:''};
      }

      const sample = inspectJson(row.rawJson, fields, '', stream.layout);
      check(!sample.error && row.readings.length === fields.length);
      row.readings.forEach(({source, deviceId, timestampMillis, field, value}, index) => {
        check(sameStream(source.stream, stream.ref) && source.position === row.position &&
          source.partition === partition && deviceId === sample.deviceId && timestampMillis === sample.timestamp);
        check(canonicalWireValue(field) === canonicalWireValue(stream.fields[index]));
        const number = value.data.value;
        check(value.kind === 'float64' && typeof number === 'string' && /^-?\d+(\.\d+)?([Ee][+-]?\d+)?$/.test(number) &&
          Number(number) === Number(sample.values[index].literal));
      });
      return {...location, ...sample};
    });
  });
}
