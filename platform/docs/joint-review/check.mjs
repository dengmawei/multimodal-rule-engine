import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {cases} from '../../workbench-ui/tests/acceptance/proxy-review/matrix.mjs';
import {hash,json,read,specialties,loadMode,evidenceHashes} from '../../workbench-ui/tests/acceptance/proxy-review/evidence.mjs';

// 在仓库内独立复算。录像这里只核对索引和已保存的 Chrome 播放记录，重新解码须访问受控原件。
const root=fileURLToPath(new URL('.',import.meta.url));
const {candidate,manifest,inputs,index,evidence}=await read(root,'index');
const base=await read(root,'manifest');
const {checked}=await read(root,'playback');
assert.match(candidate,/^(?!0{40}$)[a-f0-9]{40}$/);
assert.equal(hash(json(base)),manifest);
assert.deepEqual(await evidenceHashes(root),evidence);
assert.deepEqual((await specialties(root)).inputs,inputs);
assert.deepEqual(index.map(row=>row.id),cases.map(c=>c.id));

const deployments=new Set();
const groups={F1:'batch',F2:'batch',F3:'transfer',F4:'subscriptions',F5:'diagnosis',F6:'diagnosis'};
for (const mode of ['local','hybrid']) {
  const {results}=await loadMode(root,mode,base,deployments);
  for (const {id,path} of cases.filter(c=>c.mode===mode)) {
    const row=index.find(r=>r.id===id);
    assert.equal(row.chain,groups[path]);
    const dir=join(root,mode,row.chain);
    const round=await read(dir,'round');
    assert.deepEqual([row.round,row.started,row.finished],[round.facts.round,round.started,round.finished]);
    assert.ok([...Object.values(row.objects),...Object.values(row.versions)].every(v=>typeof v==='string' && v.trim()));
    const proxy=(await readFile(join(dir,'proxy.log'),'utf8')).replaceAll('\r\n','\n');
    assert.equal(hash(row.proxyEol==='CRLF'?proxy.replaceAll('\n','\r\n'):proxy),row.proxy);
    for (const value of results[path]) assert.equal(hash(json(value)),row.result);
    const playback=checked[row.sha256];
    assert.ok(playback.paths.includes(id+'/'+row.video) && playback.duration>0 && row.bytes>4096);
    console.log(id,row.round,proxy.trim().split('\n').length,'requests',row.video);
  }
}
for (const [sha,video] of Object.entries(checked)) {
  assert.match(sha,/^[0-9a-f]{64}$/);
  assert.ok(video.duration>0 && video.width && video.height && video.paths.length);
}
for (const path of Object.keys(groups)) {
  const [a,b]=index.filter(r=>r.id.endsWith('/'+path));
  assert.equal(a.result,b.result);
  assert.notEqual(a.proxy,b.proxy);
  assert.notEqual(a.sha256,b.sha256);
}

// 此专项独占 Kafka 与 ClickHouse，核对 Worker 制品及每个源分区，不与代理运行共用位置。
const backup=await read(root,'backup');
assert.equal(backup.storage.worker,base['worker-service/target/worker-service-0.1.0-SNAPSHOT.jar']);
assert.deepEqual(backup.registration.enabled,[true,true,false]);
assert.deepEqual(backup.offline,{local:[null,null],hybrid:[3,null],formal:[1,null]});
assert.deepEqual([backup.recovered.positions,backup.lostAck.positions,backup.restart.positions],[6,7,9]);
assert.equal(backup.restart.inserted,9);
assert.deepEqual(backup.restart.local,[4,2]);
assert.deepEqual(backup.restart.disabled,[null,null]);
assert.deepEqual(backup.conflict,{local:[4,2],hybrid:[4,null],stored:'original',refused:'different'});
assert.deepEqual(backup.verified.map(v=>[v.source,v.partition,v.offset]),[
  [0,0,0],[0,0,1],[0,0,2],[0,0,3],[0,1,0],[0,1,1],[1,0,0],[1,0,1],[1,0,2]]);
console.log('PASS',candidate,index.length,'paths',Object.keys(checked).length,'video records');
