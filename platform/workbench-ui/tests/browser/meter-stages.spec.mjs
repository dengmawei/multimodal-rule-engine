import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import {projection} from '../run-fixture.mjs';
import {checkMeter} from '../acceptance/sampling/meter.mjs';
import history from '../../../docs/managed-services/samples/joint/meter.json' with {type:'json'};
import timely from '../../../docs/managed-services/samples/joint/meter_timely.json' with {type:'json'};

let server,origin;
test.beforeAll(async()=>{
  server=await createServer({server:{host:'127.0.0.1',hmr:false,port:0,strictPort:true},logLevel:'error'});
  await server.listen();
  origin='http://127.0.0.1:'+server.httpServer.address().port;
});
test.afterAll(async()=>{await server?.close();});

// 固定回放只验证既有分段投影和原点对应关系。服务侧结算、撤权与父摘要由隔离代理另行核对。
for(const [meter,sample] of Object.entries({history,timely})){
  test('计量四阶段回放 '+meter+' 保留两个分支与签发时原点',async({page},info)=>{
    const {runtimePlan:plan,signed,progress:recorded}=sample;
    const {spaceId:space,runId}=recorded.items[0].progress.compute;
    const base='/api/control/spaces/'+space+'/runs';
    let sequence=0;
    const calls=[];
    await page.route(origin+'/workbench-runtime.json',route=>
      route.fulfill({json:{pluginOrigin:'http://localhost:54000'}}));
    await page.route(origin+'/api/**',route=>{
      const req=route.request(),path=new URL(req.url()).pathname;
      calls.push(req.method());
      if(path.endsWith('/operator-access')){
        return route.fulfill({json:{spaceId:space,actorId:'observer',graphWrite:false,upload:false,manage:false}});
      }
      if(path===base)return route.fulfill({json:{...projection(++sequence),spaceId:space,items:[]}});
      if(path===base+'/'+runId+'/progress')return route.fulfill({json:recorded});
      return route.fulfill({status:404,json:{code:'NOT_FOUND'}});
    });
    await page.goto(origin+'/?space='+space+'&view=run');
    await page.locator('#credential').fill('M'.repeat(40));
    await page.getByRole('button',{name:'连接工作台'}).click();
    const stages=page.getByRole('region',{name:'运行阶段查询'});
    await stages.getByLabel('分段观测运行 ID').fill(runId);
    const [res]=await Promise.all([page.waitForResponse(r=>r.url().includes('/progress?')),
      stages.getByRole('button',{name:'查询分段进度'}).click()]);
    await checkMeter(stages,await res.json(),{meter,space,graph:plan.graphId,revision:plan.graphRevision,
      plan,signed,recorded,report:{progress:{}},out:info.outputPath()});
    expect(calls.every(method=>method==='GET')).toBe(true);
  });
}
