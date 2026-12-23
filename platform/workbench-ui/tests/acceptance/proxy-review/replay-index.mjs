import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile, stat} from 'node:fs/promises';

// 只读核对归档中的原始字段。各路径来自不同版本，不能把它们拼成同一轮 C56 实测。
const root = new URL('./',import.meta.url);
const read = async path => JSON.parse(await readFile(new URL(path,root),'utf8'));
const history = path => read('../../../../docs/'+path+'.json');
for (const name of ['README.md','evidence/README.md','evidence/dependencies.md']) {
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
// 选择器后续复测为另一轮来源。核对实际绑定，不能拿三泵子集代签百泵预检。
const selection = await history('asset-pairing/selection/proxy-result');
assert.deepEqual([selection.conflict,selection.denied],['ASSET_REVISION_CONFLICT','FORBIDDEN']);
const bound = selection.directory.assets.flatMap(asset => asset.points.filter(p => p.binding));
assert.deepEqual(bound.map(p => [p.businessPointId,p.binding.acquisitionPointId,p.binding.bindingRevision]),
  ['061','063'].flatMap(n => ['inlet','outlet'].map(code => ['P'+n+'.'+code,'D'+n+'.'+code,'1'])));
assert.notEqual(bound[0].binding.stream.sourceInstanceId,assets.directory.assets[0].points[0].binding.stream.sourceInstanceId);

const graph = await history('graph-pressure/service');
assert.deepEqual(graph.originalSave,{writes:1,method:'GET',resultRevision:'5'});
assert.deepEqual([graph.reopenedPorts,graph.stalePreviewRejected,graph.delegatedWriteDeniedBeforeRead],[6,true,true]);

const lifecycle = await history('m1-review/lifecycle/publish');
assert.deepEqual(lifecycle.commands.map(c => [c.receipt.action,c.writes,c.lose,c.receipt.phase]),
  [['PUBLISH',1,false,'CONFIRMED'],['START',1,true,'CONFIRMED']]);
const {after} = await history('m1-review/transfer/transfer-reverse');
assert.deepEqual([after.published.version,after.run.version,after.transfer.nextPosition],['V4','V3','5']);

// M1 单分区的旧责任、仅状态提交和接续进度须能跨记录对齐，单独看版本号不足以确认恢复。
const switched = await history('m1-review/transfer/transfer-switch');
const {silent,inherited,incompatible,unchanged} = await history('m1-review/transfer/results');
const {A} = await history('m1-review/transfer/receivers');
const [command] = switched.commands;
assert.deepEqual([command.writes,command.lose,command.replay,command.receipt.phase],[1,true,'identical','CONFIRMED']);
for (const snapshot of [switched.after,silent,inherited,unchanged,command.receipt,incompatible.refusal]) {
  assert.equal(snapshot.operationId,after.operationId);
}
const [pending] = switched.after.transfer.segments[0].deliveries;
const [confirmed] = after.transfer.segments[0].deliveries;
assert.deepEqual([pending.state,confirmed.state],['UNKNOWN','ACKNOWLEDGED']);
assert.ok(confirmed.receiptId);
for (const key of ['effectId','attemptId','payloadDigest']) assert.equal(pending[key],confirmed[key]);
assert.deepEqual(A.writes.filter(w => w.effectId===pending.effectId).map(w => w.attemptId),[pending.attemptId]);
assert.deepEqual([silent.version,silent.ownerEpoch,silent.transfer.commitSeq,silent.transfer.nextPosition,
  silent.deliveries],['V4','5','1','5',[]]);
assert.deepEqual([inherited.version,inherited.ownerEpoch,inherited.transfer.nextPosition],['V3','6','5']);
assert.deepEqual(inherited.members,silent.members);
assert.deepEqual(inherited.transfer.segments,after.transfer.segments);
assert.deepEqual([incompatible.refusal.phase,incompatible.refusal.reason,unchanged.version,
  unchanged.transfer.nextPosition],['REJECTED','POINT_STATE_INCOMPATIBLE','V3','5']);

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

// 可选的本轮构建对账。固定 CSV 仅有无引号的简单字段，严格保留顺序及同值重复。
// 每笔候选核对原时间、计划时刻、正文和身份。未发 HTTP，不把候选计作外部实效。
if (process.argv.includes('--clock')) {
  const steps = await read('../../../../worker-service/target/output-plans/clock.json');
  const csv = await readFile(new URL('../../../../operator-examples/result-output/verify/clock.csv',root),'utf8');
  const published = csv.trim().split(/\r?\n/).slice(1).map(line => line.split(','))
    .filter(row => row[4]==='PUBLISHED')
    .map(([kind,position,,,,...body]) => [kind,position,...body]);
  const actual = [];
  for (const step of steps) {
    for (const item of [...step.deliveries,...step.points]) {
      const bytes = Buffer.from(item.payload,'base64');
      const body = JSON.parse(bytes.toString('utf8'));
      const digest = 'sha256:'+createHash('sha256').update(bytes).digest('hex');
      if (item.delivery) assert.equal(item.delivery.payloadDigest.value,digest);
      actual.push([step.kind,String(step.position),item.delivery?.target.targetId.value??item.point.value,
        String(body.eventTime.epochSeconds),String(body.plannedAt??''),body.fields.dp,body.outputId,digest]);
    }
  }
  assert.equal(actual.length,19);
  assert.deepEqual(actual,published);
  console.log('结果包 19 条候选与归档逐笔一致，未核验外部实效。');
}
console.log('F1～F6 专项索引可读取，目录两轮及历史抽查字段一致。未判定 C56。');
