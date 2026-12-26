import assert from 'node:assert/strict';
import {readFile,readdir} from 'node:fs/promises';
import {join} from 'node:path';
import {cases,review} from './matrix.mjs';
import {hash,platform,read} from './evidence.mjs';
import {trace} from './proxy-paths.mjs';
import '../../../../docs/joint-review/check.mjs';

// 先复算仓库中的浏览器、控制决定、接收端和专项结果。再用前端复核时固定的摘要连接受控原件。
const root=join(platform,'docs/joint-review');
const [archive]=process.argv.slice(2);
assert.ok(process.argv.length===2 || (process.argv.length===3 && archive),'参数为可选的受控归档目录');
const pinned=await read(root,'frontend');
const {candidate,manifest,index,inputs}=await read(root,'index');
const {checked}=await read(root,'playback');
assert.equal(candidate,pinned.candidate);
assert.equal(manifest,pinned.manifest);
assert.deepEqual(Object.keys(pinned.cells),cases.map(c=>c.id));
for(const name of ['index','playback']) {
  const file=name+'.json';
  const digest=pinned[name+'Sha256'];
  assert.equal(hash((await readFile(join(root,file),'utf8')).replaceAll('\r\n','\n')),digest,file);
  if(archive) assert.equal(hash(await readFile(join(archive,file))),digest,file);
}

// 首轮清单未收录 public 绑定模板。单独固定候选模板摘要，既不改写清单，也不放过额外文件。
assert.equal(hash(await readFile(join(platform,'workbench-ui/public/business-bindings.xlsx'))),
  pinned.bindingTemplateSha256);
if(archive) {
  const base=await read(root,'manifest');
  const folder='workbench-ui/dist/';
  base[folder+'business-bindings.xlsx']=pinned.bindingTemplateSha256;
  const files=(await readdir(join(platform,folder),{recursive:true,withFileTypes:true}))
    .filter(f=>f.isFile()).map(f=>join(f.parentPath,f.name).slice(platform.length).replaceAll('\\','/'));
  assert.deepEqual(files.sort(),Object.keys(base).filter(f=>f.startsWith(folder)).sort());
  for(const file of files) assert.equal(hash(await readFile(join(platform,file))),base[file],file);
  assert.deepEqual(await review(archive,candidate,manifest),[]);
  console.log('PASS dist',files.length);
}

const videos={};
for(const row of index) {
  const {id,chain,round,objects,versions}=row;
  const [mode,path]=id.split('/');
  const cell=pinned.cells[id];
  const dir=join(root,mode,chain);
  const directory=await read(dir,'directory');
  const space=directory.stream.ref.spaceId;
  const lines=(await readFile(join(dir,'proxy.log'),'utf8')).trim().split(/\r?\n/);
  assert.equal(cell.round,round,id);
  let deniedCommand;
  if(path==='F3') {
    const {commands}=await read(dir,'results');
    const denied=(await read(dir,'transfer-denied')).commands[0].receipt;
    deniedCommand=denied.requestId;
    const decisions=commands.filter(c=>c.intent.requestId===deniedCommand);
    assert.equal(decisions.length,1);
    const [decision]=decisions;
    assert.deepEqual([decision.intent.operationId,decision.phase,decision.reason,decision.effectiveOperation],
      [objects.run,'REJECTED','RUN_PACKAGE_REFERENCE_INACTIVE',null]);
    const activation=(await read(dir,'transfer-switch')).commands[0];
    assert.deepEqual([activation.receipt.requestId,activation.writes,activation.replay],[objects.command,1,'identical']);
  }
  if(path==='F6') {
    // 首轮索引的 observation 取自回执事件，原件不改写。两个入口均按各自的观测时刻复核。
    const b=await read(dir,'browser');
    assert.equal(objects.event,b.MISSING.eventId);
    assert.equal(versions.observation,b.UNKNOWN.observedAt);
    assert.deepEqual(cell.returns,[b.MISSING,b.UNKNOWN].map(r=>({event:r.eventId,observedAt:r.observedAt})));
    assert.notEqual(b.MISSING.eventId,b.UNKNOWN.eventId);
  }
  const batchGraph=path==='F1'?(await read(dir,'draft')).graphId:undefined;
  assert.deepEqual(trace(row,space,lines,{deniedCommand,batchGraph}),cell.lines,id);
  console.log(id,round,'proxy.log',cell.lines.join(','),cell.failure,'→',cell.retest);
  if(!archive) continue;

  const folder=join(archive,id);
  assert.equal(hash(await readFile(join(folder,'record.json'))),cell.recordSha256,id);
  const record=await read(folder,'record');
  const {files}=record;
  assert.deepEqual([record.objects,record.versions,record.steps,record.space,record.deployment,record.time],
    [objects,versions,row.steps,space,round,row.started+' / '+row.finished],id);
  assert.deepEqual([record.browser,record.proxy,record.apiRevision],
    ['Chrome '+directory.sessions[0].chrome,'Nginx 127.0.0.1:'+directory.gateway,'v1 / '+candidate],id);
  assert.deepEqual([files.video.file,files.video.sha256,files.proxyLog.sha256,files.expected.sha256,
    files.failure.file,files.retest.file],[row.video,row.sha256,row.proxy,row.result,cell.failure,cell.retest],id);
  assert.deepEqual(await read(folder,'permission'),{
    denied:lines.filter(line=>/ 40[13] /.test(line)),sessions:directory.sessions
  },id);
  assert.deepEqual(await read(folder,'version'),await read(dir,'round'),id);
  assert.deepEqual(await read(folder,'input'),inputs,id);
  for(const {file,sha256} of Object.values(files)) {
    if(file.endsWith('.webm')) (videos[sha256]??=[]).push(id+'/'+file);
  }
}
if(archive) assert.deepEqual(videos,Object.fromEntries(Object.entries(checked).map(([sha,v])=>[sha,v.paths])));
console.log('PASS',candidate,archive?'原件、制品与前端索引一致':'仅仓库复算，未读取录像原件或本地制品');
