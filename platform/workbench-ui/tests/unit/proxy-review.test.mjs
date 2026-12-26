import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {cases, paths, review, template} from '../acceptance/proxy-review/matrix.mjs';

const hash = value => createHash('sha256').update(value).digest('hex');
const candidate = '1'.repeat(40);
const manifest = '{"test":true}';

test('独立和混合各有六个稳定定位，无验收目录时不能交签',async t => {
  const root = await archive(t);
  assert.deepEqual(cases.map(c => c.id),['local','hybrid'].flatMap(mode =>
    [1,2,3,4,5,6].map(n => mode+'/F'+n)));
  const plans = cases.map(template);
  assert.ok(plans.every(row => row.status==='pending' && row.files.FE15 && !row.source));
  assert.ok(plans[0].files.fileImport && !plans[0].files.apiPages);
  assert.ok(plans[6].files.apiPages && !plans[6].files.fileImport);
  assert.deepEqual(plans.filter(row => row.files.FE14).map(row => row.id),
    ['local/F3','local/F4','local/F5','hybrid/F3','hybrid/F4','hybrid/F5']);
  assert.equal((await review(root,candidate,hash(manifest))).length,12);
  await assert.rejects(review(root,candidate,hash('other')),/摘要不符/);
});

async function archive(t) {
  const root = await mkdtemp(join(tmpdir(),'gewu-proxy-index-'));
  t.after(() => rm(root,{recursive:true,force:true}));
  await writeFile(join(root,'manifest.json'),manifest);
  return root;
}

// 仅在临时目录演练归档结构。内容全部为合成文本，不能用于签收。
async function fixture(root,{id,mode,path}) {
  const dir = join(root,id);
  await mkdir(dir,{recursive:true});
  const values = keys => Object.fromEntries(keys.split(' ').map(key => [key,'test-'+key]));
  const files = {};
  const row = {id,commit:candidate,manifest:hash(manifest),status:'verified',source:'C56',
    deployment:mode,environment:'real-proxy',objects:values(paths[path][1]),versions:values(paths[path][2]),
    ...values('space browser proxy time apiRevision steps differences'),files};
  for (const key of ['input','expected','browserResult','controlResult','proxyLog','video','failure',
                     'retest','version','permission','FE14','FE15','receipts','fileImport','apiPages',
                     'worker','fourScenarios']) {
    const value = ['expected','browserResult','controlResult'].includes(key)?'test-result-'+path:
      key==='input'?'test-input-'+path:'test-'+id+key;
    const file = key+'.txt';
    await writeFile(join(dir,file),value);
    files[key] = {file,sha256:hash(value)};
  }
  const save = () => writeFile(join(dir,'record.json'),JSON.stringify(row));
  await save();
  return {row,save,dir};
}

test('同候选可复核，混入样本、连接失败、越界、失权材料缺失和版本串用均逐格阻断',async t => {
  const root = await archive(t);
  const records = await Promise.all(cases.map(cell => fixture(root,cell)));
  const check = () => review(root,candidate,hash(manifest));
  assert.deepEqual(await check(),[]);
  const edits = [
    row => row.environment='fixture',
    row => row.status='connection-failed',
    row => delete row.files.FE14,
    row => row.files.failure.file='../failed.txt',
    row => row.versions.running='unknown',
    row => row.commit='2'.repeat(40),
    row => delete row.files.apiPages,
    row => delete row.files.permission,
    row => row.files.retest={...row.files.failure},
    row => row.source='FE15',
    row => row.id='local/F5',
    row => row.manifest=hash('old')
  ];
  for (const [i,edit] of edits.entries()) {
    edit(records[i].row);
    await records[i].save();
  }
  assert.deepEqual((await check()).map(gap => gap.split(' ')[0]), cases.map(c => c.id));
});

test('篡改文件、控制结果偏差和不同输入均不能沿用两模式结论',async t => {
  const root = await archive(t);
  const records = await Promise.all(cases.map(cell => fixture(root,cell)));
  await writeFile(join(records[0].dir,'video.txt'),'tampered');
  for (const [index,key] of [[1,'controlResult'],[2,'input']]) {
    const {row,dir,save} = records[index];
    await writeFile(join(dir,row.files[key].file),'different');
    row.files[key].sha256 = hash('different');
    await save();
  }
  records[4].row.files.repair={file:'repair.webm',sha256:hash('original')};
  await writeFile(join(records[4].dir,'repair.webm'),'changed');
  await records[4].save();
  records[3].row.deployment='hybrid';
  await records[3].save();
  assert.deepEqual(await review(root,candidate,hash(manifest)),[
    'local/F1 video 摘要不符 video.txt','local/F2 预期、浏览器、控制结果不一致',
    'local/F5 repair 摘要不符 repair.webm','F3 两模式不一致 input','F4 缺独立部署证据'
  ]);
});
