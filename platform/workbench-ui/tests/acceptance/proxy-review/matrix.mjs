import {createHash} from 'node:crypto';
import {createReadStream} from 'node:fs';
import {lstat, readFile, realpath} from 'node:fs/promises';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';

// 每格的定位要求。路径号只用于测试和取证，不进入业务对象或配置。
export const paths = {
  F1: ['接入与资产', 'source device point asset', 'catalog stream parser binding'],
  F2: ['模板与画布', 'template graph node port field', 'template draft package snapshot'],
  F3: ['结果与发布', 'rule target command run', 'draft published target generation'],
  F4: ['测点与订阅', 'point producer subscriber cursor', 'source subscription generation'],
  F5: ['运行与诊断', 'run partition event target attempt', 'running published generation'],
  F6: ['首页与跨页', 'run event point rule returnPosition', 'running published observation']
};
const modes = {local:'独立文件',hybrid:'混合只读 API'};
export const cases = Object.keys(modes).flatMap(mode =>
  Object.keys(paths).map(path => ({mode,path,id:mode+'/'+path})));

const digest = /^(?!0{64}$)[a-f0-9]{64}$/;
const present = value => typeof value==='string' && value.trim()!=='' &&
  !/^(unknown|pending|todo|null|未测|待补|未知)$/i.test(value.trim());

function requireEvidence(condition, label) {
  if (!condition) throw new Error(label);
}

// 逐批填写，空白记录不能触发签收。清单和检查共用同一组必填字段。
const context = ['space','deployment','browser','proxy','time','apiRevision','steps','differences'];
export function template({mode,path,id}) {
  const required = ['video','proxyLog','permission','failure','retest','version','input',
    'expected','browserResult','controlResult','FE15'];
  if (['F3','F4','F5'].includes(path)) required.push('FE14','receipts');
  if (path==='F1') required.push(mode==='local'?'fileImport':'apiPages');
  if (path==='F5') required.push('worker','fourScenarios');
  const empty = names => Object.fromEntries(names.map(name => [name,'']));
  return {id,status:'pending',source:'',environment:'',commit:'',manifest:'',...empty(context),
    objects:empty(paths[path][1].split(' ')),versions:empty(paths[path][2].split(' ')),
    files:Object.fromEntries(required.map(key => [key,{file:'',sha256:''}]))};
}

// 原始材料留在受控归档。不跟随指向其他目录的链接，录像分块核对。
async function artifact(root, ref) {
  requireEvidence(typeof ref?.file==='string' && /^[\w-]+[.][\w-]+$/.test(ref.file) &&
    typeof ref.sha256==='string' && digest.test(ref.sha256), '文件定位或 SHA-256');
  const file = join(root,ref.file);
  const stat = await lstat(file);
  requireEvidence(stat.isFile() && stat.size>0 && await realpath(file)===file, ref.file);
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  requireEvidence(hash.digest('hex')===ref.sha256, '摘要不符 '+ref.file);
}

async function checkCell(root, cell, candidate, manifest) {
  const {mode,path,id} = cell;
  const plan = template(cell);
  const dir = join(root,mode,path);
  const index = join(dir,'record.json');
  requireEvidence(await realpath(index)===index, '索引越界');
  const row = JSON.parse(await readFile(index,'utf8'));
  requireEvidence(row.id===id && row.source==='C56' && row.status==='verified' &&
    row.environment==='real-proxy', '缺 C56 实机复核或本次受阻');
  requireEvidence(row.commit===candidate && row.manifest===manifest, '候选或制品不符');

  for (const key of context) {
    requireEvidence(present(row[key]),key);
  }
  for (const group of ['objects','versions']) {
    for (const key of Object.keys(plan[group])) requireEvidence(present(row[group]?.[key]),group+'.'+key);
  }
  const required = Object.keys(plan.files);
  const {files} = row;
  for (const kind of new Set([...required,...Object.keys(files??{})])) {
    try { await artifact(dir,files?.[kind]); }
    catch (error) { throw new Error(kind+' '+error.message); }
  }
  requireEvidence(new Set(required.map(k => files[k].file.toLowerCase())).size===required.length, '复用同一文件');
  requireEvidence(files.failure.sha256!==files.retest.sha256, '缺独立复测');
  // 只比较双方归一化的业务结果。物理来源、时间和授权等差异在原件中逐笔复查。
  requireEvidence(files.expected.sha256===files.browserResult.sha256 &&
    files.expected.sha256===files.controlResult.sha256, '预期、浏览器、控制结果不一致');
  return row;
}

export async function review(folder, candidate, manifest) {
  requireEvidence(/^(?!0{40}$)[a-f0-9]{40}$/.test(candidate) && digest.test(manifest), '需指定候选提交和制品清单摘要');
  const root = await realpath(folder);
  await artifact(root,{file:'manifest.json',sha256:manifest});
  const rows = new Map(), gaps = [];
  for (const cell of cases) {
    try { rows.set(cell.id,await checkCell(root,cell,candidate,manifest)); }
    catch (error) { gaps.push(cell.id+' '+error.message); }
  }
  for (const path of Object.keys(paths)) {
    const local = rows.get('local/'+path), hybrid = rows.get('hybrid/'+path);
    if (!local || !hybrid) continue;
    if (local.deployment===hybrid.deployment || local.files.video.sha256===hybrid.files.video.sha256 ||
        local.files.proxyLog.sha256===hybrid.files.proxyLog.sha256) gaps.push(path+' 缺独立部署证据');
    for (const kind of ['input','expected']) {
      if (local.files[kind].sha256!==hybrid.files[kind].sha256) gaps.push(path+' 两模式不一致 '+kind);
    }
  }
  return gaps;
}

if (process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  const argv = process.argv.slice(2);
  if (!argv.length) {
    for (const {id,path,mode} of cases) console.log(id,modes[mode],...paths[path],id+'/record.json');
    console.log('仅列计划，未核验 C56 实机材料');
  } else if (argv.length===2 && argv[0]==='--template') {
    const cell = cases.find(item => item.id===argv[1]);
    requireEvidence(cell,'请按计划中的用例 ID 取模板');
    console.log(JSON.stringify(template(cell),null,2));
  } else {
    if (argv.length!==3) throw new Error('参数为归档目录、候选提交、制品清单 SHA-256');
    const gaps = await review(...argv);
    if (gaps.length) {
      console.error(gaps.join('\n'));
      process.exitCode = 1;
    } else console.log('12 格材料索引与归一化结果一致，仍需人工复查原件并交 C58 分项签署');
  }
}
