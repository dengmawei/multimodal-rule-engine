import {execFileSync} from 'node:child_process';
import {readFileSync,existsSync} from 'node:fs';
import assert from 'node:assert/strict';

export const commits={
  workbench:'9d3b5a952336cca78490efb6f9321346a46580c5',
  oracle:'72953a43767030b94e0ab96084cbfbb4c0735378',
  runtime:'9e3e5bead381f782f3693360fcdb278b6b2bd5fd'
};
const resources='platform/contract-json/src/test/resources/';
// 合入前从指定 Git 对象只读提取。合入后的浅检出可以直接使用同路径原件。
const bytes=new Map();
function source(commit,path){
  if(bytes.has(commit+path))return bytes.get(commit+path);
  const local=new URL('../../../../'+path,import.meta.url);
  const raw=existsSync(local)?readFileSync(local,'utf8'):
    execFileSync('git',['show',commit+':'+path],{encoding:'utf8',windowsHide:true});
  bytes.set(commit+path,raw);
  return raw;
}
const read=path=>JSON.parse(source(commits.workbench,resources+'workbench/'+path));
export const index=read('index.json');
assert.equal(index.fixtureVersion,'2.0.0');
assert.equal(index.oracleCommit,commits.oracle);
assert.equal(index.sampleVersion,'unit-temperature-late-reading.v2');
export const message=key=>read(index.messages[key]);
export const invalid=()=>read(index.invalidCases);
export const runtime=name=>JSON.parse(source(commits.runtime,resources+'runtime/v2/'+name+'.json'));
export function oracle(){
  const [head,...rows]=source(commits.oracle,'platform/docs/pump-samples/v2/'+index.caseId+'.csv').trim().split(/\r?\n/);
  const keys=head.split(',');
  return rows.map(line=>{
    const fields=line.split(',');
    assert.equal(fields.length,keys.length);
    const row=Object.fromEntries(keys.map((key,i)=>[key,fields[i]]));
    assert.equal(row.case,index.caseId);
    assert.equal(row.version,index.caseVersion);
    return row;
  });
}
