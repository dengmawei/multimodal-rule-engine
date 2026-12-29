import {createHash,randomUUID} from 'node:crypto';
import {writeFileSync} from 'node:fs';
import {join} from 'node:path';

// 只写必要的状态和关联摘要。浏览器进程中途退出时 .start 仍可与网关匹配。
export function begin(folder,stage,url,method,intent=null) {
  const id=randomUUID().replaceAll('-','');
  const path=new URL(url).pathname;
  const key=createHash('sha256').update(path+'\n'+(intent?.requestId??'')).digest('hex');
  const save=(ext,data)=>writeFileSync(join(folder,id+ext),JSON.stringify(data),{flag:'wx'});
  const action=['PUBLISH','START','ACTIVATE','ROLLBACK','STOP','PAUSE','RESUME']
    .includes(intent?.action)?intent.action:null;
  save('.start',{stage,key,method,action,startMs:Date.now()});
  return {
    headers:{'X-Rehearsal-Id':id},
    end(http,body) {
      const value=body?.reason??body?.code;
      const code=typeof value==='string' && /^[A-Z][A-Z0-9_]{1,79}$/.test(value)?value:null;
      const explicit=code && !['UNKNOWN','RESULT_UNKNOWN','COMMAND_NOT_OBSERVED'].includes(code);
      let outcome='UNKNOWN';
      if (!intent) {
        if ([403,409].includes(http) && explicit) outcome='PLAN_REJECTED';
        if (http===200 && body?.graphId && body.graphRevision && body.planFingerprint) outcome='PLAN_READ';
      } else if (intent.requestId && action &&
          Object.entries(intent).every(([k,v])=>body?.[k]===v)) {
        if (http===200 && (body.phase==='CONFIRMED'||(body.phase==='REJECTED' && explicit))) outcome=body.phase;
        if (http===202 && body.phase==='PENDING') outcome='PENDING';
      }
      save('.end',{http,outcome,code,endMs:Date.now()});
    }
  };
}

// F3 单次提交的回执若未送达，只能按本次命令身份查证。绝不跟随重定向或重试写入。
export async function original(api,folder,stage,url,headers,intent) {
  const trace=begin(folder,stage,url,'GET',intent);
  const response=await api.get(url+'/'+encodeURIComponent(intent.requestId),
    {headers:{...headers,...trace.headers},maxRedirects:0,maxRetries:0});
  const body=await response.json().catch(()=>null);
  trace.end(response.status(),body);
  if (response.status()!==200 || !body) throw new Error('原命令终局不可用');
  return body;
}
