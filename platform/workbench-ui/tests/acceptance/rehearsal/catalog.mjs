import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {mappingPlan, parseCatalogJson, readSnapshot} from '../../../src/acquisition/source-catalog.js';

const {file, port, token, stream, devices} = JSON.parse(readFileSync(0, 'utf8'));
const {spaceId, sourceInstanceId} = stream.ref;
const path = '/v1/spaces/'+spaceId+'/sources/'+sourceInstanceId+'/catalog';
const pages = file && readFileSync(file, 'utf8').trim().split('\n');
const reads = [];

// 混合模式只读回环目录。断页必须使整批失败，重取从首页开始。
async function read(number, version) {
  if (pages) return parseCatalogJson(pages[number-1]);
  const query = '?pageNumber='+number+(version ? '&snapshotVersion='+version : '');
  const res = await fetch('http://127.0.0.1:'+port+path+query, {
    redirect:'error', headers:{Authorization:'Bearer '+token}
  });
  reads.push([number,res.status]);
  const body = parseCatalogJson(await res.text());
  if (!res.ok) throw Object.assign(new Error('目录拒绝'),{code:body.code,status:res.status});
  return body;
}

if (!pages) {
  await assert.rejects(readSnapshot(stream.ref,read),{code:'SOURCE_UNAVAILABLE',status:503});
  assert.deepEqual(reads,[[1,200],[2,503],[2,503]]);
}
const snapshot = await readSnapshot(stream.ref,read);
const plan = mappingPlan(stream,[],snapshot);
assert.ok(!plan.blocked && plan.rows.length);
for (const {deviceId,point} of plan.rows) {
  const device = devices.find(d=>d.deviceId===deviceId);
  point.acquisitionPointId = device.points.find(p=>p.fieldPath===point.fieldPath).acquisitionPointId;
}
assert.deepEqual(plan.batch, devices);
process.stdout.write(JSON.stringify({sourceInstanceId,version:snapshot.version,reads,devices:plan.batch}));
