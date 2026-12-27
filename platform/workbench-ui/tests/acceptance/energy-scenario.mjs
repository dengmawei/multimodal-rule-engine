import {expect} from '@playwright/test';
import {mkdir,writeFile} from 'node:fs/promises';
import {join} from 'node:path';

// 复用控制器和原包服务，不替换预检、错误或保存响应。仅显式指定证据目录才追加专项编辑。
export async function editEnergy({page,kind,section,success,button,preview,output}){
  const detail=page.getByRole('region',{name:'电量节点配置'});
  const select=async id=>{
    await page.locator('[data-node-id="'+id+'"] .graph-node-handle').click();
    await expect(detail).toContainText('PARTIAL');
  };
  const apply=async sequence=>{
    await button('应用计量参数并预检').click();
    await expect(section).toContainText('编辑 '+sequence);
    await success();
    await expect(detail).toContainText('PARTIAL');
  };
  await mkdir(output,{recursive:true});
  if(kind==='METER'){
    await select('delta');
    await expect(detail).toContainText('范围 meters / V1');
    await expect(detail).toContainText('继承日历 line / V1');
    await detail.getByLabel('最大可比间隔').fill('86400000');
    await detail.getByLabel('原始模数').fill('12345678901234567890.125000');
    await apply(3);
    await page.getByTitle('断开至 shift / in').click();
    await expect(section).toContainText('预检受阻',{timeout:15000});
    const diagnostic=detail.getByRole('button',{name:/SCENARIO_EDGE_MISSING/});
    await expect(diagnostic).toContainText('/ports/in');
    await diagnostic.click();
    await expect(page.locator('.graph-node-selected')).toHaveAttribute('data-node-id','shift');
    await expect(detail.locator('form')).toHaveCount(0);
    await detail.screenshot({path:join(output,'missing-edge.png')});
    await button('撤销').click();
    await expect(section).toContainText('编辑 5');
    await success();
    await expect(detail.getByLabel('班报截止延迟')).toHaveValue('12000');
    await detail.getByLabel('班报截止延迟').fill('300000');
    await detail.getByLabel('日报截止延迟').fill('900000');
    await apply(6);
    await select('day');
    await expect(detail.getByLabel('班报截止延迟')).toHaveValue('300000');
    await expect(detail.getByLabel('日报截止延迟')).toHaveValue('900000');
  }else{
    await select('integral');
    await expect(detail.getByLabel('采样有效期')).toHaveValue('12000');
    await detail.getByLabel('固定周期').fill('900000');
    await detail.getByLabel('纪元偏移').fill('900000');
    await button('应用计量参数并预检').click();
    await expect(detail.getByRole('alert')).toContainText('偏移必须小于固定周期');
    await expect(detail.getByLabel('纪元偏移')).toBeFocused();
    await expect(section).toContainText('编辑 2');
    await detail.getByLabel('纪元偏移').fill('30000');
    await detail.getByLabel('采样有效期').fill('600000');
    await apply(3);
  }
  await expect(button('运行此修订')).toHaveCount(0);
  await expect(button('调试规则')).toHaveCount(0);
  await detail.screenshot({path:join(output,kind+'.png')});
  return preview.scenario.bindingDigest;
}

export async function verifyEnergy({page,kind,url,params,graph,scope,saved,submitted,output,binding}){
  expect(scope.bindingDigest).toBe(binding);
  if(kind==='METER'){
    expect(scope.calendar).toEqual({resourceId:'line',publishedVersion:'1',spaceId:'plant',origin:'ASSET_INHERITED'});
    expect(params.delta.maxGapMillis).toBe(86400000);
    expect(params.delta.modulus).toBe('12345678901234567890.125000');
    expect([params.shift.delayMillis,params.day.delayMillis]).toEqual([300000,900000]);
    expect(graph.edges.map(e=>[e.from.nodeId,e.to.nodeId]).sort()).toEqual([['delta','day'],['delta','shift']]);
  }else{
    expect(scope.calendar).toBeNull();
    expect(params.integral).toEqual({direction:'IMPORT',field:'power',periodMillis:900000,offsetMillis:30000,validForMillis:600000});
    expect(graph.edges).toHaveLength(0);
  }
  const denied=await page.request.post(url+'/saves',{data:submitted});
  expect(denied.status()).toBe(401);
  await writeFile(join(output,kind+'.json'),JSON.stringify({kind,revision:saved.revision,scope,graph,
    status:saved.analysis.status,unauthenticated:denied.status()},null,2)+'\n');
}
