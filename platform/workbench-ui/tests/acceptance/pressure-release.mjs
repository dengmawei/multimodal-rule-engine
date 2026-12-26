import {chromium,expect} from '@playwright/test';
import {createServer} from 'vite';
import {writeFile} from 'node:fs/promises';
import {join} from 'node:path';

// 目录与上游字段是本地模板输入。把真实输出表单产生的配置交给服务编译，不手写结果节点。
const folder=process.argv[2];
const memberIds=['P101','P102'];
const targets=['point','archive','notify'].map(id=>({
  id,spaceId:'plant',objectId:'G1',bindingRevision:'1',memberIds,
  kind:id==='point'?'POINT':'HTTP',fields:{value:{type:'FLOAT64',unit:'MPa'}}
}));
targets[0].pointScope={pointCode:'dp',members:memberIds.map(assetId=>({
  assetId,businessPointId:assetId+'.dp',inputs:['inlet','outlet'].map(role=>({
    role,kind:role==='inlet'?'TRIGGER':'VALUE',point:{assetId,businessPointId:assetId+'.'+role}
  }))
}))};
await writeFile(join(folder,'targets.json'),JSON.stringify(targets,null,2));
const vite=await createServer({server:{host:'127.0.0.1',port:0,hmr:false}});
await vite.listen();
const browser=await chromium.launch({channel:'chrome',headless:true});
try{
  const page=await browser.newPage({viewport:{width:1260,height:820}});
  const origin='http://127.0.0.1:'+vite.httpServer.address().port;
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route(origin+'/',route=>route.fulfill({contentType:'text/html',body:
    '<!doctype html><html lang="zh"><meta charset="utf-8"><style>body{padding:32px;font:16px system-ui;background:#f6f8fa;color:#193746;--line:#aec6d0;--raised:white;--muted:#456174;--primary:#136f64}button,select{padding:8px;font:inherit}</style><main></main></html>'}));
  await page.goto(origin);
  page.setDefaultTimeout(5000);
  await page.evaluate(async ([targets,revision])=>{
    const {mount}=await import('/tests/acceptance/pressure-form.js');
    await mount(targets,revision);
  },[targets,process.argv[3]]);
  const pick=id=>page.getByRole('navigation').getByRole('button').filter({hasText:id}).click();
  for(const {id} of targets){
    await pick(id);
    await page.getByLabel('授权目标').selectOption(id);
    await page.getByLabel('映射 value').selectOption('dp');
    if(id==='point')await page.getByText('确认随发布建点 2 个').click();
    if(id==='notify'){
      await page.getByLabel('发布策略').selectOption('ON_CHANGE');
      await page.getByRole('checkbox',{name:'value'}).check();
    }
  }
  await expect(page.getByRole('status')).toContainText('本地未发现冲突');
  const save=async file=>writeFile(join(folder,file),JSON.stringify(await page.evaluate(()=>window.draft()),null,2));
  await save('form.json');
  await pick('point');
  await page.screenshot({path:join(folder,'form.png')});
  await pick('archive');
  await page.getByLabel('映射 value').selectOption('mid');
  await save('edit.json');
  await page.screenshot({path:join(folder,'edit.png')});
  expect(errors).toEqual([]);
}finally{
  await browser.close();
  await vite.close();
}
