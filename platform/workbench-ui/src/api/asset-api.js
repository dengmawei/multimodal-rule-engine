import {identity, revision} from '../preview/wire-values.js';
import {check} from '../acquisition/stream.js';
import {directory, comparison} from '../assets/model.js';

/** 维护与快照均经当前空间会话请求。目录无权或服务未部署时不回退到本地样本。 */
export class AssetApi {
  constructor(client, space) {
    this.client = client;
    this.space = identity(space);
    this.base = '/api/control/spaces/' + space + '/assets';
  }

  read() {
    return this.client.checked(this.client.call(this.base), data => directory(data,this.space));
  }

  graph(group) {
    return this.client.call(this.base + '/groups/' + identity(group) + '/graph');
  }

  parts(asset) {
    return this.client.call(this.base + '/instances/' + identity(asset) + '/parts');
  }

  preflight(rows) {
    return this.client.call(this.base + '/bindings/preflight', 'POST', {rows});
  }

  preview(kind, body, apply = false) {
    check(['relations','upgrades'].includes(kind));
    return this.client.call(this.base + '/' + kind + (apply ? '/apply' : '/preview'), 'POST', body);
  }

  compare(group, ref) {
    const query = new URLSearchParams({revision:ref.revision, contentDigest:ref.contentDigest,
      groupRevision:group.revision});
    const request = this.client.call(this.base + '/groups/' + identity(group.groupId) + '/comparison?' + query);
    return this.client.checked(request, data => comparison(data,ref,group));
  }

  change({kind,id,expectedRevision,body}) {
    const request = this.client.call(this.base + '/' + kind, 'POST', {id,expectedRevision,...body});
    return this.client.checked(request, result => {
      check(result.spaceId === this.space && result.id === id &&
        revision(result.revision) > revision(expectedRevision));
      return result;
    });
  }
}
