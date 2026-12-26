import assert from 'node:assert/strict';

// 按实际操作顺序定位同一空间、对象和修订的请求。共享部署的目录拒绝不能代替其他路径的权限证据。
export function trace(row,space,lines,{deniedCommand,batchGraph}={}) {
  const {objects:o,versions:v,id}=row;
  const control='/api/control/spaces/'+space;
  const graph='/api/workbench/spaces/'+space+'/graphs/'+(batchGraph??o.graph);
  const drafts=graph+'/revisions/'+v.draft+'/pressure-drafts/1';
  const commands=control+'/runs/'+o.run+'/commands';
  const activity=control+'/assets/instances/P101/points/'+o.point+'/dependencies';
  const receipts=control+'/runs/'+o.run+'/deliveries';
  const runs=control+'/runs';
  const steps={
    F1:[['POST',control+'/acquisition/registrations',403],['POST',control+'/acquisition/registrations',200],
      ['POST',graph+'/saves',200],['POST',control+'/assets/bindings',200],['POST',graph+'/saves',200]],
    F2:[['POST',graph+'/saves',409],['POST',drafts,403],['GET',drafts,404],
      ['POST',drafts,200],['GET',drafts,200]],
    // 撤销包引用由控制服务在 HTTP 200 回执内拒绝。丢响应后按原请求查证，再显式重放同一意图。
    F3:[['GET',commands+'/'+deniedCommand,200],
      ['GET',commands+'/'+o.command,200],['GET',commands+'/'+o.command,200],['POST',commands,200]],
    F4:[['GET',activity,200],['GET',activity,403],['GET',activity,200]],
    F5:[['GET',receipts,200],['GET',receipts,404],['GET',receipts,400],
      ['GET',receipts,403],['GET',receipts,200]],
    F6:[['GET',runs,401],['GET',runs,403],['GET',runs,200]]
  };
  let next=0;
  return steps[id.split('/')[1]].map(([method,path,status])=>{
    const suffix=['',method,path,status,status].join(' ');
    while(next<lines.length && !lines[next].endsWith(suffix)) next++;
    assert.ok(next<lines.length,id+' 缺少有序代理记录'+suffix);
    return ++next;
  });
}
