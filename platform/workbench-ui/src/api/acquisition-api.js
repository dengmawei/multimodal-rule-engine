import {canonicalWireValue, identity, revision} from '../preview/wire-values.js';
import {check, pointFields, position, sameStream, streamRef} from '../acquisition/stream.js';
import {directoryPage} from '../acquisition/directory.js';
import {inspectSample} from '../acquisition/sample.js';
import {parseCatalogJson} from '../acquisition/source-catalog.js';

function topicName(topic) {
  check(typeof topic === 'string' && /^[a-zA-Z0-9._-]{1,249}$/.test(topic) && !['.', '..'].includes(topic));
  return topic;
}

function verifyStream(actual, requested) {
  check(actual.formatVersion === 1 && sameStream(actual.ref, requested.ref));
  check(canonicalWireValue(actual.fields) === canonicalWireValue(requested.fields));
}

/** 只允许一条完整的单值展开或一个拒绝位置，不展示另一来源或修订的部分读数。 */
function previewRows(value, request) {
  verifyStream(value.stream, request.stream);
  const fields = pointFields(request.stream.fields);
  check(Array.isArray(value.samples) && value.samples.length <= request.limit);
  let last = BigInt(request.position) - 1n;
  return value.samples.map(row => {
    check(row.partition === request.partition && BigInt(position(row.position)) > last);
    last = BigInt(row.position);
    check(Array.isArray(row.readings));
    if (row.pointer != null) {
      check(row.readings.length === 0 && typeof row.pointer === 'string' && row.pointer.startsWith('/'));
      // 无关字段名可能含有敏感内容，非声明位置只展示根路径。
      const allowed = ['/', '/deviceId', '/timestamp', '/properties', ...fields.map(f => '/' + f.fieldPath.replace('.', '/'))];
      return inspectSample({...row, pointer: allowed.includes(row.pointer) ? row.pointer : '/'}, fields);
    }

    const sample = inspectSample(row, fields);
    check(row.readings.length === fields.length);
    row.readings.forEach(({source, deviceId, timestampMillis, field}, index) => {
      check(sameStream(source.stream, request.stream.ref) && source.position === row.position &&
        source.partition === row.partition && deviceId === sample.deviceId && timestampMillis === sample.timestamp);
      check(canonicalWireValue(field) === canonicalWireValue(request.stream.fields[index]));
    });
    return sample;
  });
}

/** 控制服务独占 Kafka 连接。工作台只使用本次空间会话，从授权主题进入来源实例。 */
export class AcquisitionApi {
  constructor(client, space) {
    this.client = client;
    this.space = identity(space);
    this.base = '/api/control/spaces/' + this.space + '/acquisition';
  }

  topics() {
    return this.client.checked(this.client.call(this.base + '/topics'), ({topics}) => {
      check(Array.isArray(topics) && new Set(topics).size === topics.length);
      return topics.map(topicName);
    });
  }

  source(topic) {
    const query = new URLSearchParams({topic: topicName(topic)});
    return this.client.checked(this.client.call(this.base + '/source?' + query), value => {
      const {clusterId, topicId, partitions, sourceInstanceId} = value;
      check(value.topic === topic && typeof clusterId === 'string' && typeof topicId === 'string' &&
        /^[A-Za-z0-9_-]+$/.test(clusterId) && /^[A-Za-z0-9_-]+$/.test(topicId));
      check(identity(sourceInstanceId) === 'kafka.' + clusterId + '.' + topicId);
      check(Array.isArray(partitions) && partitions.length &&
        partitions.every(p => Number.isInteger(p) && p >= 0 && p <= 2147483647));
      const origin = {topic, clusterId, topicId, sourceInstanceId, partitions};
      // 兼容只返回元数据的来源。未提供观测时不得从连接成功推断任一消费组在运行。
      if (value.observation) origin.observation = value.observation;
      return origin;
    });
  }

  preview(origin, settings, signal) {
    const {stream, partition, start, limit} = settings;
    check(streamRef(stream.ref, this.space).sourceInstanceId === origin.sourceInstanceId);
    check(origin.partitions.includes(partition) && Number.isInteger(limit) && limit >= 1 && limit <= 32);
    const body = {topic: origin.topic, stream, partition, position: position(start), limit};
    const read = this.client.call(this.base + '/preview', 'POST', body, signal, {timeoutMillis: 30000});
    return this.client.checked(read, value => previewRows(value, body));
  }

  register(origin, stream, devices) {
    check(streamRef(stream.ref, this.space).sourceInstanceId === origin.sourceInstanceId);
    const body = {topic: origin.topic, stream, devices};
    return this.client.checked(this.client.call(this.base + '/registrations', 'POST', body), receipt => {
      verifyStream(receipt.stream, stream);
      check(Array.isArray(receipt.devices) && receipt.devices.length === devices.length);
      devices.forEach((device, i) => check(canonicalWireValue(receipt.devices[i]) === canonicalWireValue(device)));
      return receipt.devices;
    });
  }

  // 仅访问同源受控入口。对端地址、凭据交换及每页授权由宿主负责，文件不能指定请求地址。
  sourcePage(ref, pageNumber, snapshotVersion) {
    check(ref.spaceId === this.space);
    const instance = identity(ref.sourceInstanceId);
    const query = new URLSearchParams({pageNumber:String(pageNumber)});
    if (snapshotVersion !== undefined) {
      revision(snapshotVersion);
      query.set('snapshotVersion', snapshotVersion);
    }
    const path = '/v1/spaces/' + this.space + '/sources/' + instance + '/catalog?' + query;
    return this.client.call(path, 'GET', null, undefined, {parse:parseCatalogJson});
  }

  catalog(ref, after = null) {
    const {streamId, streamRevision, parserRevision} = ref;
    identity(streamId);
    revision(streamRevision);
    revision(parserRevision);
    check(ref.spaceId === this.space);
    const query = new URLSearchParams({streamId, streamRevision, parserRevision, limit: '20'});
    if (after !== null) query.set('after', identity(after));
    return this.client.checked(this.client.call(this.base + '/catalog?' + query), page => {
      // 只有主动按历史修订查询时才从目录取得来源。选点和回跳要求逐项复核原引用。
      check(page.nextAfter === null || typeof page.nextAfter === 'string');
      const expected = ref.sourceInstanceId === undefined
        ? {...ref, sourceInstanceId: page.stream.ref.sourceInstanceId} : ref;
      return directoryPage(page.stream, page.points, page.nextAfter, expected);
    });
  }
}
