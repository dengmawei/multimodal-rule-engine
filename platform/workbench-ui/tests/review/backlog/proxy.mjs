// 在 workbench-ui 目录运行。只代理本轮回环夹具，使用独立前缀和 PID，不读取共享配置。
import {spawn,execFileSync} from 'node:child_process';
import {once} from 'node:events';
import {createServer} from 'node:net';
import {resolve} from 'node:path';
import {mkdir,mkdtemp,readFile,writeFile,access} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
import {chromium} from '@playwright/test';

const nginx=resolve(process.argv[2]);
const output=resolve(process.argv[3]);
await access('dist/index.html');
await mkdir(output,{recursive:true});
const prefix=await mkdtemp(resolve('node_modules','backlog-'));
await mkdir(prefix+'/logs');
await mkdir(prefix+'/temp');
const ports=await Promise.all([0,1].map(async()=>{
  const server=createServer().listen(0,'127.0.0.1');
  await once(server,'listening');
  return server;
}));
const [proxy,fixture]=ports.map(p=>p.address().port);
const conf=`events {}
http {
  types { text/html html; text/css css; application/javascript js; image/svg+xml svg; }
  log_format minimal '$request_method $uri $status $upstream_status';
  access_log logs/access.log minimal;
  server {
    listen 127.0.0.1:${proxy};
    root "${resolve('dist').replaceAll('\\','/')}";
    location /api/ { proxy_pass http://127.0.0.1:${fixture}; }
    location = /workbench-runtime.json { proxy_pass http://127.0.0.1:${fixture}; }
  }
}`;
await writeFile(prefix+'/nginx.conf',conf);
const args=['-p',prefix+'/','-c','nginx.conf'];
const options={cwd:prefix,windowsHide:true};
for (const port of ports) port.close();
execFileSync(nginx,[...args,'-t'],options);
const processHandle=spawn(nginx,args,{...options,stdio:'inherit'});
const exit=once(processHandle,'exit');
try {
  const browser=await chromium.launch({channel:'chrome'});
  const chrome=browser.version();
  await browser.close();
  const child=spawn(process.execPath,['node_modules/@playwright/test/cli.js','test','run-monitor.spec.mjs','--grep','backlog-'],
    {stdio:'inherit',windowsHide:true,env:{...process.env,RUN_PROXY_PORT:String(proxy),
      RUN_FIXTURE_PORT:String(fixture),RUN_EVIDENCE:output}});
  const [code]=await once(child,'exit');
  assert.equal(code,0);
  const hash=async name=>createHash('sha256').update(await readFile(name)).digest('hex');
  await writeFile(output+'/environment.json',JSON.stringify({chrome,node:process.version,
    nginxSha256:await hash(nginx),configSha256:await hash(prefix+'/nginx.conf'),
    lockSha256:await hash('package-lock.json'),indexSha256:await hash('dist/index.html'),
    upstream:'fixed responses',proxy,fixture},null,2)+'\n');
} finally {
  if (processHandle.exitCode==null) execFileSync(nginx,[...args,'-s','quit'],options);
  await exit;
  const log=await readFile(prefix+'/logs/access.log','utf8');
  await writeFile(output+'/proxy.txt',log.replaceAll('\r\n','\n'));
  assert.match(log,/GET \/api\/control\/spaces\/plant\/runs 200 200/);
  assert.match(log,/GET \/api\/control\/spaces\/plant\/runs 403 403/);
}
