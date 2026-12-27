import {test,expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {createServer} from 'vite';

let vite,origin;
test.beforeAll(async()=>{
  vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
  await vite.listen();
  origin='http://localhost:'+vite.httpServer.address().port;
});
test.afterAll(async()=>{await vite?.close();});
const sample=JSON.parse(readFileSync(new URL('../../../workbench-service/src/test/scenarios/scenario-planning/WINDOW.json',import.meta.url)));
const {edit,scenario}=sample;
const catalog=Object.entries(sample.request.packages).map(([operatorType,pin],i)=>({
  ...pin,operatorType,operationId:'op'+i,packageId:operatorType,packageVersion:'1.0.0',state:'AVAILABLE'
}));
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const section=page=>page.getByRole('region',{name:'场景建图与预检'});

async function open(page,graphWrite){
  const requests=[];
  const analysis={status:'PARTIAL',diagnostics:[],nodes:[],plan:null};
  await page.route('**/workbench-runtime.json',route=>route.fulfill({json:{pluginOrigin:'http://127.0.0.1:55999'}}));
  await page.route(origin+'/api/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname;
    const send=(json,status=200)=>route.fulfill({json,status});
    if(path.endsWith('/operator-access'))return send({actorId:'alice',spaceId:'plant',graphWrite,manage:false,upload:false});
    if(path.endsWith('/catalog'))return send({items:catalog,nextAfter:null});
    if(path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
    if(path.endsWith('/graphs/graph'))return send({graphId:'graph',title:edit.title,revision:'1',graphJson:edit.graphJson,
      editorStateJson:edit.editorStateJson,analysis});
    if(request.method()==='POST')requests.push(path);
    if(path.endsWith('/plan-preview')&&graphWrite){
      const input=request.postDataJSON();
      const raw=['graph','1',input.title,input.graphJson,input.editorStateJson].map(s=>s.length+':'+s).join('');
      const strict=input.graphJson.includes('STRICT');
      return send({graphId:'graph',revision:'1',saveId:input.saveId,
        inputFingerprint:'sha256:'+createHash('sha256').update(raw).digest('hex'),
        scenario:strict?{...scenario,editSequence:JSON.parse(input.editorStateJson).scenarioPlan.editSequence,status:'BLOCKED',fingerprint:null,clocks:{}}:scenario,
        analysis:strict?{...analysis,status:'INVALID',diagnostics:[{code:'TRUSTED_PROGRESS_REQUIRED',
          nodeId:'window',severity:'ERROR',fieldPath:'/policy'}]}:analysis});
    }
    return send({code:'FORBIDDEN'},403);
  });
  await page.goto(origin+'/?space=plant&view=graph&graph=graph&revision=1');
  await page.getByLabel('空间 ID').fill('plant');
  await page.getByLabel('测试访问凭据').fill('x'.repeat(32));
  await button(page,'连接工作台').click();
  await expect(section(page)).toContainText('修订 1');
  return requests;
}

test('保存的场景不代表当前授权，图读不触发重建、预检或策略申请',async({page})=>{
  const requests=await open(page,false);
  await expect(section(page)).toContainText('只读');
  await expect(section(page)).toContainText('不可试算或运行');
  await expect(section(page)).not.toContainText('PRECHECKED');
  await expect(button(page,'换组或重建')).toHaveCount(0);
  await expect(button(page,'核对可信进度并应用完整策略')).toHaveCount(0);
  await expect(button(page,'保存草稿')).toBeDisabled();
  expect(requests).toEqual([]);
});

test('只读场景结果页在目录拒绝时禁用应用，不发预检与保存',async({page})=>{
  const requests=await open(page,false);
  await button(page,'结果输出视图').click();
  const panel=page.getByRole('region',{name:'场景发布目标'});
  await expect(panel.getByRole('alert')).toContainText('FORBIDDEN');
  await expect(button(page,'应用目标并预检')).toBeDisabled();
  await expect(button(page,'添加目标')).toBeDisabled();
  expect(requests).toEqual([]);
});

test('及时策略获准不推定可信进度，完整策略拒绝后保留原编辑序号和两节点参数',async({page})=>{
  const requests=await open(page,true);
  await expect(section(page)).toContainText('PRECHECKED');
  await button(page,'核对可信进度并应用完整策略').click();
  await expect(page.getByRole('alert')).toContainText('TRUSTED_PROGRESS_REQUIRED window /policy');
  await expect(section(page)).toContainText('编辑 0');
  await expect(section(page).getByRole('button',{name:/及时/})).toHaveCount(2);
  await expect(button(page,'保存草稿')).toBeDisabled();
  expect(requests).toEqual(Array(2).fill('/api/workbench/spaces/plant/graphs/graph/plan-preview'));
});
