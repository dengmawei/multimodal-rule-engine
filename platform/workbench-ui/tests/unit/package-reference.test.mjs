import test from 'node:test';
import assert from 'node:assert/strict';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
import {checkDescriptor,declaration,mismatch,restriction,verifyReference,versionActions} from '../../src/catalog/package-reference.js';
import {CatalogManagement} from '../../src/catalog/catalog-management.js';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};

const item={packageDigest:'sha256:'+'3'.repeat(64),operatorType:'supplier.any',packageId:'any',packageVersion:'1',
  operationId:'install-7',catalogGeneration:'9007199254740993',state:'AVAILABLE',selection:'LISTED'};

test('归档说明必须同时匹配原包摘要、类型、版本和包 ID',()=>{
  assert.equal(new Set(Object.values(guides).map(row=>row.packageId)).size,4);
  for(const [digest,row] of Object.entries(guides)){
    const {packageId,operatorType,packageVersion}=row;
    const manifest={packageId,operatorType,packageVersion};
    const result=declaration(manifest,digest);
    assert.deepEqual(result.ports,row.ports);
    assert.deepEqual(result.example,row.example);
    assert.equal(declaration(manifest,item.packageDigest).ports,null);
    for(const key of Object.keys(manifest))assert.equal(declaration({...manifest,[key]:'other'},digest).example,null);
  }
});

test('旧目录沿用可用状态，推荐标识不能代替审核、宿主验证或新增授权',()=>{
  assert.equal(restriction({state:'AVAILABLE'}),'');
  assert.equal(restriction(item),'');
  assert.equal(restriction({...item,selection:'PENDING_REVIEW'}),'待审核');
  assert.equal(restriction({...item,selection:'RESTRICTED'}),'禁止新引用');
  assert.equal(restriction({...item,state:'REJECTED',selection:'RECOMMENDED'}),'验证未通过');
  assert.deepEqual(versionActions(item),['RECOMMEND','RESTRICT']);
  assert.deepEqual(versionActions({...item,selection:'RESTRICTED'}),[]);
  assert.deepEqual(versionActions({...item,selection:'PENDING_REVIEW'}),['LIST']);
  assert.equal(restriction({...item,state:'DISABLED'}),'已禁用');
});

test('目录兼容未受管包，拒绝未知上架策略',async()=>{
  let selection='LISTED';
  const api=new WorkbenchApi({origin:'http://localhost',bearer:'s'.repeat(40),
    fetch:async()=>Response.json({items:[{...item,selection}],nextAfter:null})});
  assert.deepEqual((await api.catalog('space')).items[0],item);
  selection=null;
  assert.equal(restriction((await api.catalog('space')).items[0]),'');
  for(const invalid of [{},['LISTED'],'UNKNOWN']){
    selection=invalid;
    await assert.rejects(api.catalog('space'),/RESPONSE_INVALID/);
  }
});

test('目录复查使用原游标和安装记录，拒绝身份、版本、上架状态或代次漂移',async()=>{
  const original={...item,pageAfter:'previous'};
  let current={...item,selection:'RECOMMENDED'};
  const api={
    async catalog(space,cursor){assert.equal(space,'mine');assert.equal(cursor,'previous');return {items:[current]};},
    async descriptor(space,digest){assert.equal(digest,item.packageDigest);return item;}
  };
  await verifyReference(api,'mine',original);
  for(const change of [{operationId:'new'},{packageDigest:'sha256:'+'4'.repeat(64)},{operatorType:'supplier.other'},
    {packageId:'other'},{packageVersion:'2'},{catalogGeneration:'9007199254740994'},
    {selection:'RESTRICTED'},{selection:null}]){
    current={...item,...change};
    assert.ok(mismatch(original,current));
    await assert.rejects(verifyReference(api,'mine',original));
  }
  assert.equal(original.catalogGeneration,'9007199254740993');
  assert.throws(()=>checkDescriptor(item,{...item,packageVersion:'2'}),/不符/);
});

test('版本回执绑定原代次与验证尝试，响应失配只能按原意图显式重试',async()=>{
  const calls=[];
  const receipt={actorId:'manager',requestId:'original',digest:item.packageDigest,operatorType:item.operatorType,
    catalogGeneration:item.catalogGeneration,validationAttemptId:'check-7',action:'RESTRICT',reason:'停止新增'};
  const model=new CatalogManagement({call:async(...args)=>{
    calls.push(args);
    if(calls.length===1)return {...receipt,validationAttemptId:'other'};
    if(calls.length===2)return {...receipt,catalogGeneration:Number(item.catalogGeneration)};
    return receipt;
  }},'space',()=> 'original');
  await model.decide('RESTRICT',item,'停止新增','manager','check-7');
  assert.equal(model.current.phase,'UNKNOWN');
  await assert.rejects(model.submit('disable',item,'other'),/QUERY_ORIGINAL_FIRST/);
  await model.retryDecision();
  assert.equal(model.current.phase,'UNKNOWN');
  await model.retryDecision();
  assert.equal(model.current.phase,'CONFIRMED');
  assert.deepEqual(calls[2],calls[0]);
  assert.deepEqual(calls[0],['/api/t08/spaces/space/catalog/'+item.packageDigest+'/versions/RESTRICT','POST',
    {requestId:'original',expectedGeneration:item.catalogGeneration,reason:'停止新增'}]);
});

test('端口和示例仅从精确包声明读取，失真数值、重名端口不作为预览输入',()=>{
  const ports=[{direction:'OUTPUT',portId:'supplier-port',description:'测点读数'}];
  const info=declaration({annotations:{'gewu:ports':JSON.stringify(ports),'gewu:example':'{"precision":"0.00000000000000001"}'}});
  assert.deepEqual(info.ports,ports);
  assert.equal(info.example.precision,'0.00000000000000001');
  assert.equal(declaration({}).ports,null);
  assert.equal(declaration({annotations:{'gewu:ports':JSON.stringify([...ports,...ports])}}).ports,null);
  assert.equal(declaration({annotations:{'gewu:example':'{"count":9007199254740993}'}}).example,null);
});
