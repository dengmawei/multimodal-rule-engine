import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile,readdir} from 'node:fs/promises';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {execFileSync} from 'node:child_process';
import {batch,transfer,subscriptions,diagnosis,confirm} from './compare.mjs';

export const read=async (folder,name)=>JSON.parse(await readFile(join(folder,name+'.json'),'utf8'));
export const hash=bytes=>createHash('sha256').update(bytes).digest('hex');
export const json=o=>JSON.stringify(o,null,2)+'\n';
export const platform=fileURLToPath(new URL('../../../../',import.meta.url));
// 受控专项仅作为独立交叉检查，不往代理记录补事件。
export async function specialties(root) {
  execFileSync(process.env.PYTHON ?? 'python',
    ['-B','-X','utf8',join(platform,'docs/sampling/transfer/check.py'),join(root,'dual')],{stdio:'inherit'});
  // 物理来源与字段路径不同。草稿还原的业务范围、逐点绑定、分组和分母须完全相同。
  for (const name of ['scope','groups']) {
    assert.deepEqual(await read(join(root,'local/batch'),name),await read(join(root,'hybrid/batch'),name));
  }
  const inputs={};
  for(const name of ['build-support/local-integration/pump-samples/v1/pumps.csv',
    'build-verification/src/test/resources/group-temperature/v1/readings.jsonl',
    'operator-examples/result-output/verify/joint/joint-clock.csv']) {
    inputs[name]=hash(await readFile(join(platform,name)));
  }
  const dual=await Promise.all(['activate-query','rollback-submit','subscription','archive-requests','notify-requests']
    .map(name=>read(join(root,'dual'),name)));
  const windows=await read(root,'windows');
  assert.deepEqual(windows.map(w=>w.subscriptions[0].state),['GAP','RETENTION','CURRENT']);
  assert.deepEqual(windows.at(-1).subscriptions.map(s=>s.count),[5,1,5]);
  assert.equal(windows.at(-1).subscriptions[2].recovered,3);
  return {inputs,dual,windows};
}

export async function loadChain(root,mode,base,deployments,name,files) {
  const dir=join(root,mode,name);
  assert.deepEqual(await read(dir,'manifest'),base);
  const record={dir};
  for(const key of ['round','directory',...files.split(' ')]) record[key]=await read(dir,key);
  const {round,directory:d}=record;
  assert.equal(round.mode,mode);
  assert.equal(round.chain,name);
  assert.equal(d.mode,mode);
  assert.ok(d.origin.topic.endsWith(round.facts.round));
  assert.equal(d.stream.ref.sourceInstanceId,d.origin.sourceInstanceId);
  assert.equal(d.origin.sourceInstanceId,'kafka.'+d.origin.clusterId+'.'+d.origin.topicId);
  assert.equal(d.sessions[0].chrome,d.sessions[1].chrome);
  assert.deepEqual(d.sessions.map(s=>[s.role,s.writes[0][1]]),[['reader',403],['writer',200]]);
  assert.deepEqual(d.sessions.flatMap(s=>s.external.map(e=>e[1])),
    mode==='local'?[]:[200,503,503,...Array(9).fill(200)]);
  for(const id of [round.facts.round,d.origin.sourceInstanceId]) {
    assert.ok(!deployments.has(id),'复用了部署或物理来源');
    deployments.add(id);
  }
  // 目录文件与 HTTP 对端来自同一份三个页面，核对页序、来源、字段与实际登记的设备。
  const pages=(await readFile(join(dir,'catalog.jsonl'),'utf8')).trim().split(/\r?\n/).map(line=>JSON.parse(line));
  assert.deepEqual(pages.map(p=>p.pageNumber),[1,2,3]);
  const points=pages.flatMap(p=>{
    assert.equal(p.snapshotVersion,'7');
    assert.equal(p.totalPoints,d.points.length);
    assert.equal(p.items.length,p.pageSize);
    const {spaceId,sourceInstanceId}=d.stream.ref;
    assert.deepEqual(p.source,{spaceId,sourceInstanceId});
    return p.items.map(item=>{
      assert.deepEqual(item.field,d.stream.fields.find(f=>f.pointCode===item.pointName));
      return [item.deviceId,item.pointName];
    });
  });
  assert.deepEqual(points.sort(),d.points.map(([device,code])=>[device,code]).sort());
  const audit=(await readFile(join(dir,'proxy.log'),'utf8')).trim().split(/\r?\n/);
  for(const line of audit) {
    const [time,method,path,status,upstream]=line.split(' ');
    assert.ok(Date.parse(round.started)<=Number(time)*1000 && Number(time)*1000<=Date.parse(round.finished));
    assert.ok(method && path.startsWith('/api/') && !path.includes('?'));
    assert.equal(status,upstream);
    assert.match(status,/^[234]\d\d$/);
  }
  for (const session of d.sessions) {
    const [[endpoint,status]]=session.writes;
    assert.ok(audit.some(line=>line.endsWith(' POST '+endpoint+' '+status+' '+status)),'登记代理回执缺失');
  }
  record.denied=audit.filter(line=>/ 40[13] /.test(line));
  assert.ok(record.denied.length);
  return record;
}

export async function loadMode(root,mode,base,deployments) {
  const chain=(...args)=>loadChain(root,mode,base,deployments,...args);
  const a=await chain('batch','groups batch pressure temperature rejections scope draft operators');
  const t=await chain('transfer','results receivers transfer-initial transfer-switch transfer-reverse transfer-race transfer-timeout transfer-denied');
  const s=await chain('subscriptions','browser');
  const d=await chain('diagnosis','browser journal create repair');
  for(const stage of ['race','timeout']) {
    assert.deepEqual(t['transfer-'+stage].commands[0].receipt,t.results[stage].final);
  }
  assert.equal(t['transfer-denied'].commands[0].receipt.reason,'RUN_PACKAGE_REFERENCE_INACTIVE');
  const {result:r,answers}=a.operators;
  assert.equal(a.operators.round,a.round.facts.round);
  for (const [key,value] of Object.entries(a.directory.stream.ref)) assert.equal(r.stream[key].value,value);
  assert.equal(r['P061-0'].fields.dp,.7);
  assert.deepEqual(r.powerSample.percent,[80,50,80]);
  assert.equal(r.powerSample.mean,70);
  assert.equal(r.producers.length,99);
  assert.deepEqual([14999,15000,16000].map(ms=>r['GB20-'+ms].valid),[40,39,40]);
  assert.equal(r['GA20-12000'].point.fields.mean,.8);
  assert.equal(r['GB20-14999'].point.fields.mean,.7975);
  assert.deepEqual(r['GB20-15000'].expired,['P061']);
  assert.equal(r['GB20-15000'].point.kind,'INVALIDATED');
  assert.equal(r['P061-16000'].fields.dp,.4);
  assert.equal(r['GB20-16000'].point.fields.mean,.79);
  assert.deepEqual(r.deliveries.map(d=>[d.targetId,d.state]),[['A','ACKNOWLEDGED'],['B','UNKNOWN']]);
  assert.equal(answers[0].attemptId,answers[1].attemptId);
  assert.deepEqual(answers.map(x=>x.state),['UNKNOWN','ACKNOWLEDGED']);
  assert.deepEqual(answers[0],r.deliveries[1]);
  for(const delivery of r.deliveries) {
    const {targetId:id,effectId,attemptId,payloadDigest}=delivery;
    const requests=a.operators.receipts['requests'+id], effects=a.operators.receipts['effects'+id];
    assert.deepEqual(requests.map(r=>[r.method,r.fault]),id==='A'?[['PUT','NONE']]:
      [['PUT','LOST'],['GET','UNAVAILABLE'],['GET','NONE']]);
    for (const request of requests) {
      assert.deepEqual([request.effectId,request.attemptId,request.payloadDigest],[effectId,attemptId,payloadDigest]);
    }
    assert.deepEqual(Object.keys(effects),[effectId]);
    const {proof,payload}=effects[effectId];
    assert.equal(payload,requests[0].payload);
    assert.equal('sha256:'+hash(payload),payloadDigest);
    assert.equal(JSON.parse(payload).fields.mean,.79);
    assert.deepEqual(proof,{targetId:id,effectId,payloadDigest,receiptId:id==='A'?delivery.receiptId:answers[1].receiptId});
  }
  assert.equal(a.temperature.preview.analysis.status,'VALID');
  assert.equal(a.temperature.links.length,3);
  assert.equal(a.rejections.firstBlocker.code,'EDGE_SOURCE_PORT_NOT_FOUND');
  const detail=s.browser.assets.detail, activity=detail.activity;
  assert.deepEqual(activity.subscriptions.map(x=>[x.mode,x.count,x.recovered,x.state]),[
    ['RESIDENT',2,0,'CURRENT'],['FIRST',1,0,'CURRENT'],['RESTORED',2,1,'CURRENT']]);
  const results={...batch(a),...transfer({...t,initial:t['transfer-initial'],change:t['transfer-switch'],
    reverse:t['transfer-reverse']}),...subscriptions(s),...diagnosis(d)};
  for (const [path,pair] of Object.entries(results)) confirm(path,pair);
  return {a,t,s,d,results};
}

// 仓库文本统一 LF。原件的字节摘要另随各格 record 和代理索引保存。
export async function evidenceHashes(root) {
  const textHash=async file=>hash((await readFile(file,'utf8')).replaceAll('\r\n','\n'));
  const entries={};
  for (const dir of ['dual',...['local','hybrid'].flatMap(mode=>
    ['batch','transfer','subscriptions','diagnosis'].map(chain=>mode+'/'+chain))]) {
    const files=await readdir(join(root,dir));
    for (const file of files.sort()) {
      if (!/^[\w-]+\.jsonl?$/.test(file) && file!=='proxy.log') continue;
      entries[dir+'/'+file]=await textHash(join(root,dir,file));
    }
  }
  entries['windows.json']=await textHash(join(root,'windows.json'));
  return entries;
}
