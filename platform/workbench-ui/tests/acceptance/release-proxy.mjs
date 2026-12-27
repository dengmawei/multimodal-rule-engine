// 本机独立前缀运行 Nginx。正式服务探测仅允许无凭据 GET，不能代替有授权的业务联调。
import {spawn,spawnSync} from 'node:child_process';
import {once} from 'node:events';
import {mkdirSync,mkdtempSync,writeFileSync,realpathSync} from 'node:fs';
import {createServer} from 'node:net';
import {resolve} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import assert from 'node:assert/strict';

const [executable,option]=process.argv.slice(2);
const managed=option==='--managed';
const controlPort=managed?null:option;
assert.ok(executable,'请指定本机 Nginx 可执行文件');
if(controlPort)assert.ok(/^\d+$/.test(controlPort)&&Number(controlPort)>0&&Number(controlPort)<=65535);
const nginx=realpathSync(executable);
const dist=realpathSync('dist').replaceAll('\\','/');
assert.ok(!/["$\n\r]/.test(dist));
const dir=mkdtempSync(resolve('node_modules','release-proxy-'));
mkdirSync(dir+'/logs');
mkdirSync(dir+'/temp');
const prefix=dir.replaceAll('\\','/')+'/';

async function reserve(){
  const socket=createServer().listen(0,'127.0.0.1');
  await once(socket,'listening');
  return socket;
}
const web=await reserve(),fixture=await reserve();
const port=web.address().port,upstream=controlPort??fixture.address().port;
const origin='http://127.0.0.1:'+port;
writeFileSync(dir+'/nginx.conf',`worker_processes 1;
events { worker_connections 128; }
http {
  log_format audit '$request_method $uri $status $upstream_status';
  access_log logs/access.log audit;
  types { text/html html; text/css css; application/javascript js; }
  server {
    listen 127.0.0.1:${port};
    root "${dist}";
    location / { try_files $uri $uri/ /index.html; }
    location ~ ^/(api/|workbench-runtime\\.json$) {
      proxy_pass http://127.0.0.1:${upstream};
      proxy_set_header Host $http_host;
      proxy_set_header Cookie "";
      proxy_set_header X-Gewu-Service-Authorization "";
      proxy_cache off;
      proxy_next_upstream off;
      proxy_read_timeout 90s;
    }
  }
}`);
web.close();
fixture.close();
const args=['-p',prefix,'-c','nginx.conf'];
const options={cwd:dir,windowsHide:true,stdio:'inherit'};
assert.equal(spawnSync(nginx,[...args,'-t'],options).status,0);
const server=spawn(nginx,args,options);
console.log('本次记录',dir);
try{
  for(let attempt=0;attempt<50;attempt++){
    if(server.exitCode!==null)throw Error('Nginx 未能启动');
    if(await fetch(origin).then(r=>r.ok,()=>false))break;
    await delay(100);
  }
  assert.equal((await fetch(origin)).status,200);
  if(controlPort){
    const response=await fetch(origin+'/api/control/spaces/demo/runs',{redirect:'manual'});
    console.log('控制服务无凭据探测',response.status);
    assert.ok([401,403].includes(response.status),'未取得明确的权限拒绝，不能确认服务可用');
  }else{
    const test=spawn(process.execPath,['node_modules/@playwright/test/cli.js','test',
      managed?'run-monitor.spec.mjs':'graph-temperature.spec.mjs','--grep',managed?'managed-':'候选偏好|候选属于|完整接续',
      '--workers=1','--output',dir+'/results'],{
      stdio:'inherit',windowsHide:true,env:{...process.env,GRAPH_EVIDENCE:dir+'/evidence',
        RUN_EVIDENCE:dir+'/evidence',RUN_FIXTURE_PORT:String(upstream),RUN_PROXY_PORT:String(port),
        GRAPH_FIXTURE_PORT:String(upstream),GRAPH_MANAGEMENT_PORT:String(port)}
    });
    const [code]=await once(test,'exit');
    assert.equal(code,0);
  }
}finally{
  if(server.exitCode===null){
    assert.equal(spawnSync(nginx,[...args,'-s','quit'],options).status,0);
    if(server.exitCode===null)await once(server,'exit');
  }
}
