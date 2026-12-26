import assert from 'node:assert/strict';
import {mkdir, readFile, writeFile, copyFile, stat, readdir} from 'node:fs/promises';
import {join, resolve} from 'node:path';
import {execFileSync} from 'node:child_process';
import {cases,review,template} from './matrix.mjs';
import {expected} from './compare.mjs';
import {read,hash,json,platform,specialties,loadMode,evidenceHashes} from './evidence.mjs';

// 只读取指定轮的脱敏业务材料。无成功终局、缺录像或跨轮拼接均不得出具通过索引。
const [source,destination,candidate]=process.argv.slice(2);
assert.match(candidate,/^(?!0{40}$)[a-f0-9]{40}$/);
execFileSync('git',['cat-file','-e',candidate+'^{commit}'],{cwd:platform});
const root=resolve(source), out=resolve(destination);
const {inputs,dual,windows}=await specialties(root);
const base=await read(join(root,'local/batch'),'manifest');
const manifest=hash(json(base));
for(const [file,digest] of Object.entries(base)) {
  assert.match(file,/^(workbench-ui\/dist\/(assets\/)?|[a-z-]+-service\/target\/)[\w.-]+$/);
  assert.equal(hash(await readFile(join(platform,file))),digest,'本地制品不符 '+file);
}
assert.ok(Object.keys(base).filter(path=>path.endsWith('.jar')).length===4);
assert.ok(Object.keys(base).some(path=>path.endsWith('.js')));
await mkdir(out);
await writeFile(join(out,'manifest.json'),json(base));
const deployments=new Set();
const index=[];
for(const mode of ['local','hybrid']) {
  const {a,t,s,d,results}=await loadMode(root,mode,base,deployments);
  const r=a.operators.result, detail=s.browser.assets.detail, activity=detail.activity;
  const diag=d.browser.UNKNOWN, graph=a.draft.graphId, flow=t['transfer-switch'];
  const stream=a.directory.stream.ref;
  const nodes=a.temperature.preview.analysis.nodes;
  const snapshot=JSON.parse(nodes[0].normalizedConfigJson).snapshot;
  const specifications={
    F1:[a,'writer.webm',mode+'-interrupted.png',mode+'-writer.png',
      [stream.sourceInstanceId,'D061','D061.outlet','P061'],['7',stream.streamRevision,stream.parserRevision,'1'],
      '目录断页后从首页重取，拒绝只读登记，核对 198 点并补绑出口。'],
    F2:[a,'batch.webm','rejections.json','temperature.json',
      ['pump',graph,'P061','outlet','P061.outlet'],['1',a.draft.revision,nodes.map(n=>n.packageDigest).join(' / '),snapshot.revision],
      '排除直报，拆分两份草稿并查原回执，另在均温画布核对三条连线和错接端口。'],
    F3:[t,'transfer-switch.webm','transfer-denied.json','transfer-reverse.json',
      [flow.after.graphId,'A R7 / B R1',flow.commands[0].receipt.requestId,t.results.operation],
      [flow.after.run.graphRevision,flow.after.published.version,'7 / 1',flow.after.ownerEpoch],
      '均温独立发布和启动，撤销包引用，超时和丢响应后查原命令，结清旧责任并逆向接续。'],
    F4:[s,'assets.webm','viewer.png','assets.png',
      [detail.point.businessPointId,detail.upstream[0].graphId,'restored',activity.position],
      [detail.bindingRevision,activity.sequence,activity.epoch],
      '切断首个 Worker，核对接管事件和订阅，受限身份复查影响路径，原身份再次读回。'],
    F5:[d,'diagnosis.webm','UNKNOWN.png','receipt-return.png',
      [diag.operationId,diag.frames[0].partitionId,diag.eventId,diag.deliveries[0].targetId,d.journal.attemptId],
      [diag.version,diag.latestVersion,diag.ownerEpoch],
      '补齐到期成员，模拟接收后断连，按原尝试查证，再核对时间回退未推进。'],
    F6:[d,'diagnosis.webm','MISSING.png','home-return.png',
      [diag.operationId,d.browser.homeReturn.target.event,'bp101de',diag.graphId,d.browser.homeReturn.filter],
      [d.browser.MISSING.version,d.browser.MISSING.latestVersion,d.browser.MISSING.observedAt],
      '首页从缺员和待查回执分别进入原事件，返回核对筛选、目标及焦点。']
  };
  for(const cell of cases.filter(c=>c.mode===mode)) {
    const path=cell.path;
    const [chainData,video,failure,retest,objects,versions,steps]=specifications[path];
    const {dir,round,directory,denied}=chainData;
    const folder=join(out,cell.id);
    await mkdir(folder,{recursive:true});
    const row=template(cell);
    const fields=(obj,list)=>Object.keys(obj).forEach((key,i)=>obj[key]=list[i]);
    fields(row.objects,objects);
    fields(row.versions,versions);
    Object.assign(row,{source:'C56',environment:'real-proxy',status:'verified',commit:candidate,manifest,
      space:directory.stream.ref.spaceId,deployment:round.facts.round,time:round.started+' / '+round.finished,
      browser:'Chrome '+directory.sessions[0].chrome,proxy:'Nginx 127.0.0.1:'+directory.gateway,
      apiRevision:'v1 / '+candidate,steps,
      differences:(mode==='local'?'本地 JSONL':'受控只读三页 API')+
        '，'+directory.stream.ref.streamId+' 解析 R'+directory.stream.ref.parserRevision+
        '。压差订阅游标和独立功率输入受控，F5、F6 共用同一连续事件录像。'});
    const values={permission:{denied,sessions:directory.sessions},version:round,
      input:inputs,expected:expected[path],browserResult:results[path][0],controlResult:results[path][1],
      FE15:a.operators,FE14:dual,receipts:path==='F3'?t.receivers:path==='F4'?{windows,activity}:d.journal.target,
      worker:d.journal,fourScenarios:{temperature:t.receivers,pressure:r['P061-0'],power:r.powerSample,
        mean:[r['GB20-15000'],r['GB20-16000']]}};
    // 同一次连续操作的原件随路径存放，禁止用摘要代替可定位的运行与失败材料。
    const copies={video,proxyLog:'proxy.log',failure,retest,fileImport:'catalog.jsonl',apiPages:'catalog.jsonl'};
    const extra={
      F1:['reader.webm','batch.webm','batch.json','groups.json','scope.json'],
      F2:['pressure.json','batch.json','draft.json','scope.json'],
      F3:['results.json','create.json',...(await readdir(t.dir)).filter(name=>
        /^transfer-[\w-]+\.json$/.test(name) && name!==failure && name!==retest)],
      F4:['viewer.webm','browser.json'],
      F5:['browser.json','create.webm','repair.webm','create.json','repair.json'],
      F6:['browser.json','journal.json']
    };
    // F1/2 与 F5/6 分别共享部署。每段录像随所属操作留存，包括拒绝、改绑、重启后的再操作。
    if (['F3','F4','F5'].includes(path)) {
      for (const name of await readdir(dir)) {
        if (name.endsWith('.webm') && name!==video && !extra[path].includes(name)) extra[path].push(name);
      }
    }
    for(const name of ['directory.json',...extra[path]]) {
      copies[name]=name;
      row.files[name]={};
    }
    for(const key of Object.keys(row.files)) {
      const file=copies[key]??key+'.json', target=join(folder,file);
      if(copies[key]) await copyFile(join(dir,file),target);
      else await writeFile(target,json(values[key]));
      const bytes=await readFile(target);
      assert.ok(bytes.length>0);
      if(key==='video') assert.ok(bytes.length>4096 && bytes.subarray(0,4).toString('hex')==='1a45dfa3');
      row.files[key]={file,sha256:hash(bytes)};
    }
    await writeFile(join(folder,'record.json'),json(row));
    index.push({id:cell.id,chain:round.chain,round:row.deployment,steps,objects:row.objects,versions:row.versions,
      started:round.started,finished:round.finished,video,bytes:(await stat(join(dir,video))).size,
      sha256:row.files.video.sha256,proxy:row.files.proxyLog.sha256,
      proxyEol:(await readFile(join(dir,'proxy.log'),'utf8')).includes('\r\n')?'CRLF':'LF',result:row.files.controlResult.sha256});
  }
}
assert.deepEqual(await review(out,candidate,manifest),[]);
await writeFile(join(out,'index.json'),json({candidate,manifest,inputs,index,evidence:await evidenceHashes(root)}));
console.log('12 paths reconciled',candidate,manifest);
