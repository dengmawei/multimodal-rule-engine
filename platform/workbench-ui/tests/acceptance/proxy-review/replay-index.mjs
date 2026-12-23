import assert from 'node:assert/strict';
import {readFile, stat} from 'node:fs/promises';

// 只读核对归档中的原始字段。各路径来自不同版本，不能把它们拼成同一轮 C56 实测。
const root = new URL('./',import.meta.url);
const read = async path => JSON.parse(await readFile(new URL(path,root),'utf8'));
const history = path => read('../../../../docs/'+path+'.json');
for (const name of ['README.md','evidence/README.md']) {
  const file = new URL(name,root);
  const md = await readFile(file,'utf8');
  for (const [,link] of md.matchAll(/\]\((?!https:)([^)]+)\)/g)) {
    const target = await stat(new URL(link,file));
    assert.ok(target.isFile() && target.size>0,link);
  }
}

const local = await read('evidence/local.json');
const hybrid = await read('evidence/hybrid.json');
assert.notEqual(local.round,hybrid.round);
assert.notEqual(local.stream.ref.sourceInstanceId,hybrid.stream.ref.sourceInstanceId);
const expected = ['D001','D002','D003'].flatMap(id =>
  ['inlet','outlet'].map(code => [id,code,id+'-'+code]));
for (const [record,mode,revision] of [[local,'local','1'],[hybrid,'hybrid','2']]) {
  assert.equal(record.mode,mode);
  assert.equal(record.stream.ref.streamRevision,'1');
  assert.equal(record.stream.ref.parserRevision,revision);
  assert.deepEqual(record.points,expected);
  const audit = record.proxyAudit.map(line => line.split(' '));
  for (const [,path,status,upstream] of audit) assert.equal(status,upstream,path);
  const writes = audit.filter(([method]) => method==='POST').map(([,path,status]) => [path,+status]);
  assert.deepEqual(record.sessions.map(s => s.role),['reader','writer']);
  assert.deepEqual(writes,record.sessions.flatMap(s => s.writes));
  assert.deepEqual(writes.map(([,status]) => status),[403,200]);
  const pages = audit.filter(([,path]) => path.startsWith('/v1/')).map(([, ,status]) => +status);
  assert.deepEqual(pages,record.sessions.flatMap(s => s.external.map(([,status]) => status)));
  assert.deepEqual(pages,mode==='local'?[]:[200,503,503,...Array(9).fill(200)]);
}
const assets = await history('asset-pairing/proxy-result');
assert.deepEqual([assets.conflict,assets.denied],['ASSET_REVISION_CONFLICT','FORBIDDEN']);

const graph = await history('graph-pressure/service');
assert.deepEqual(graph.originalSave,{writes:1,method:'GET',resultRevision:'5'});
assert.deepEqual([graph.reopenedPorts,graph.stalePreviewRejected,graph.delegatedWriteDeniedBeforeRead],[6,true,true]);

const lifecycle = await history('m1-review/lifecycle/publish');
assert.deepEqual(lifecycle.commands.map(c => [c.receipt.action,c.writes,c.lose,c.receipt.phase]),
  [['PUBLISH',1,false,'CONFIRMED'],['START',1,true,'CONFIRMED']]);
const {after} = await history('m1-review/transfer/transfer-reverse');
assert.deepEqual([after.published.version,after.run.version,after.transfer.nextPosition],['V4','V3','5']);

const recovery = await history('m1-review/point-recovery');
assert.equal(recovery.damagedLog.pause.reason,'PARTITION_REPLAY_GAP');
assert.equal(recovery.damagedLog.redisUnchanged,true);
assert.deepEqual(recovery.replayed,[2,3]);

const browser = await history('run-overview/proxy/browser');
const journal = await history('run-overview/proxy/journal');
assert.deepEqual(browser.seen,Array(9).fill('GET'));
assert.deepEqual(journal.target.applied,[journal.effectId]);
assert.deepEqual(journal.target['put-requests'],[journal.effectId+' '+journal.attemptId]);

const {target,filter,query} = browser.homeReturn;
const partition = journal.head.partition;
assert.equal(filter,'MISSING');
assert.equal(query,target.node);
assert.deepEqual([target.space,target.scope,target.group,target.version],
  [partition.spaceId.value,partition.runScope.value,partition.partitionId.value,partition.version.value]);
console.log('F1～F6 专项索引可读取，目录两轮及历史抽查字段一致。未判定 C56。');
