import {test} from 'node:test';
import {GraphApi} from '../../src/api/graph-api.js';
import assert from 'node:assert/strict';
import {locateSampling,readSampling,samplingReceipt} from '../../src/run/sampling-publication.js';
import {emptyFilters,filterRuns,focusCounts,runAssessment,summarizeRuns} from '../../src/home/run-summary.js';
import {checkProjection} from '../../src/run/diagnostics.js';
import {projection} from '../run-fixture.mjs';
import history from '../review/sampling-meter/history/approved.json' with {type:'json'};
import timely from '../review/sampling-meter/timely/approved.json' with {type:'json'};
import historyService from '../review/sampling-meter/history/services.json' with {type:'json'};
import timelyService from '../review/sampling-meter/timely/services.json' with {type:'json'};

const plan={graphId:'pump',graphRevision:'1',planFingerprint:'sha256:'+'c'.repeat(64)};
const receipt={...plan,action:'START',requestId:'launch',instance:'RUNNING',effectiveOperation:'run-1',
  phase:'CONFIRMED',reason:null,controlRevision:'1',revision:'2'};
const version={graphRevision:'1',planFingerprint:plan.planFingerprint,id:'release',groupId:'G1',
  snapshotRevision:'1',members:['P101'],targets:['A R7'],changes:[],version:'V1'};
const current={graphId:'pump',published:version,run:{...version,id:'instance'},operationId:'run-1',
  instance:'RUNNING',controlRevision:'2',ownerEpoch:'1',actions:[]};
const audit={...current,published:{...version,targets:[]},run:{...current.run,targets:[]}};
const row={...plan,operationId:'run-1',groupId:'G1',version:'V1',controlRevision:'2',ownerEpoch:'1',instance:'RUNNING'};
test('受管中断单列，不能混入运行中计数，缺少受管决定或带旧曲线的响应不可信',()=>{
  const data=projection();
  const stopped={...data.items[0],cause:'MANAGED_INTERRUPTED',calculation:'INTERRUPTED',
    managedRevision:'2',actions:['STOP'],history:[],frames:[]};
  data.items=[stopped];
  checkProjection('plant',data);
  const summary=summarizeRuns(data.items,true,20);
  assert.equal(summary.counts.issue,1);
  assert.equal(focusCounts(summary.rows).running,0);
  for(const instance of ['RUNNING','INTERRUPTED']){
    assert.equal(filterRuns(summary.rows,{...emptyFilters(),instance},'','').length,Number(instance==='INTERRUPTED'));
  }
  assert.equal(runAssessment(stopped,false).expired,true);
  for(const invalid of [{actions:['RESUME']},{managedRevision:null},{stageCurve:{}},{calculation:'WAITING'}]){
    assert.throws(()=>checkProjection('plant',{...data,items:[{...stopped,...invalid}]}));
  }
});
function api(responses,calls=[],space='plant'){
  return {space,client:{
    checked:async(work,check)=>check(await work),
    call:async(path,method,body)=>{
      assert.equal(method,'GET');
      assert.equal(body,null);
      calls.push(path);
      const data=responses.shift();
      if(data instanceof Error)throw data;
      return data;
    }
  }};
}

test('计量原命令允许审计版本没有外发目标，正式点规则仍拒绝空目标',async()=>{
  const match=await readSampling(api([plan,receipt,audit]),'pump','1','launch');
  assert.ok(match.running&&match.published);
  assert.equal(locateSampling(match,[{...row,graphRevision:undefined,planFingerprint:undefined}]),undefined);
  assert.equal(locateSampling(match,[row]),row);
  await assert.rejects(()=>new GraphApi(api([audit]).client,'plant').pointVersions('pump'),/RESPONSE_INVALID/);
  for(const targets of [undefined,null,[{}]]){
    const bad={...audit,run:{...audit.run,targets}};
    await assert.rejects(()=>readSampling(api([plan,receipt,bad]),'pump','1','launch'),/RESPONSE_INVALID/);
  }
});

test('历史与全天班计量定位拒绝缺字段的旧摘要和同次运行的受管编译指纹',async()=>{
  for(const [page,service] of [[history,historyService],[timely,timelyService]]){
    const {observation,commands,run,navigation}=page;
    const {compiled,parent,runtimePlan}=service;
    assert.equal(navigation,'list');
    assert.ok(!Object.hasOwn(observation,'graphRevision')&&!Object.hasOwn(observation,'planFingerprint'));
    const status={...observation,run,published:null,actions:[]};
    const {spaceId,runId}=service.progress.items[0].progress.compute;
    assert.equal(runId,runtimePlan.operationId);
    const client=api([compiled,commands.start,status],[],spaceId);
    const result=await readSampling(client,compiled.graphId,compiled.graphRevision,'start');
    assert.equal(result.running,true);
    assert.equal(locateSampling(result,[observation]),undefined);

    // 撤权后父摘要保留原图身份，仅在单测中核对历史定位。不能用它填充运行中摘要或证明页面直达。
    assert.equal(parent.cause,'MANAGED_INTERRUPTED');
    assert.equal(parent.operationId,runtimePlan.operationId);
    assert.equal(parent.planFingerprint,runtimePlan.planFingerprint);
    assert.equal(locateSampling(result,[parent]),parent);
    assert.match(runtimePlan.compiledFingerprint,/^sha256:[0-9a-f]{64}$/);
    assert.notEqual(runtimePlan.compiledFingerprint,runtimePlan.planFingerprint);
    assert.equal(locateSampling(result,[{...parent,planFingerprint:runtimePlan.compiledFingerprint}]),undefined);
  }
});

test('计量定位只认同一原启动及当前审计版，缺任一字段、错指纹或旧请求均不定位',async()=>{
  const result=await readSampling(api([plan,receipt,audit]),'pump','1','launch');
  for(const change of [{graphRevision:undefined},{planFingerprint:undefined},{graphRevision:'2'},
    {planFingerprint:'sha256:'+'d'.repeat(64)},{version:'V2'},{eventExpired:true}]){
    const mismatch={...row,...change};
    assert.equal(locateSampling(result,[mismatch]),undefined);
    assert.equal(locateSampling(result,[mismatch,row]),row);
  }
  const prior={...receipt,requestId:'prior',effectiveOperation:'previous'};
  const old=await readSampling(api([plan,prior,audit]),'pump','1','prior');
  assert.equal(locateSampling(old,[row]),undefined);
  await assert.rejects(()=>readSampling(api([plan,prior,audit]),'pump','1','launch'),/SAMPLING_EVIDENCE_INVALID/);
});

test('相同图和运行号的异空间响应必须在总览入口被拒绝',async()=>{
  // 空间在快照外层，先经过与 useObservation 相同的校验再向定位入口提供行。
  const sample=projection();
  sample.items=[{...sample.items[0],...row,runScope:row.operationId}];
  const calls=[];
  const client=api([plan,receipt,audit],calls);
  const result=await readSampling(client,'pump','1','launch');
  assert.ok(calls.length===3&&calls.every(path=>path.includes('/spaces/plant/')));
  const locate=data=>locateSampling(result,checkProjection(client.space,data).items);
  assert.equal(locate(sample),sample.items[0]);
  assert.throws(()=>locate({...sample,spaceId:'other'}),/INVALID_OBSERVATION/);
});

test('采样计划仅按原修订读取，403、错版和非法输入不继续查询原命令',async()=>{
  for(const data of [new Error('SAMPLING_PUBLICATION_DENIED'),{...plan,graphRevision:'2'},
    {...plan,graphId:'other'},{...plan,planFingerprint:'missing'},{...plan,proof:{}}]){
    const calls=[];
    await assert.rejects(()=>readSampling(api([data],calls),'pump','1','launch'));
    assert.deepEqual(calls,['/api/workbench/spaces/plant/graphs/pump/revisions/1/scenario-publication']);
  }
  const calls=[];
  await assert.rejects(()=>readSampling(api([],calls),'pump','1','../launch'));
  assert.deepEqual(calls,[]);
});

test('只读查原请求，不能用新实例、旧控制修订或同名其他机组替代',async()=>{
  const calls=[];
  const result=await readSampling(api([plan,receipt,current],calls),'pump','1','launch');
  assert.deepEqual(calls.slice(1),['/api/control/spaces/plant/point-rules/pump/commands/launch',
    '/api/control/spaces/plant/point-rules/pump']);
  assert.equal(locateSampling(result,[row]),row);
  for(const change of [{version:'V2'},{graphId:'other'},{groupId:'other'},{operationId:'run-2'},
    {controlRevision:'1'},{ownerEpoch:'2'},{eventExpired:true},{planFingerprint:null},{graphRevision:'2'}]){
    assert.equal(locateSampling(result,[{...row,...change}]),undefined);
  }
  const newer=await readSampling(api([plan,receipt,{...current,operationId:'run-2'}]),'pump','1','launch');
  assert.equal(locateSampling(newer,[{...row,operationId:'run-2'}]),undefined);
  await assert.rejects(()=>readSampling(api([plan,receipt,{...current,controlRevision:'1'}]),'pump','1','launch'));
});

test('发布确认与启动、拒绝和未决分开，错指纹或请求不得采信',()=>{
  const check=data=>samplingReceipt(plan,'launch',{...receipt,...data});
  assert.equal(check({action:'PUBLISH',instance:'IDLE',effectiveOperation:null}).action,'PUBLISH');
  for(const change of [{planFingerprint:'sha256:'+'b'.repeat(64)},{action:'STOP'},{effectiveOperation:null},
    {requestId:'other'},{revision:'3'},{instance:'IDLE'},{phase:'PENDING'}])assert.throws(()=>check(change));
  const pending={instance:null,effectiveOperation:null,revision:null,phase:'PENDING'};
  assert.equal(check(pending).phase,'PENDING');
  assert.equal(check({...pending,phase:'REJECTED',reason:'SCOPE_DENIED'}).phase,'REJECTED');
});

test('等待输入保留未知，不能从运行中推断已有计算和交付',()=>{
  const waiting={...row,cause:'WAITING_INPUT',calculation:'WAITING',commit:'NONE',delivery:'NONE',
    nodes:[],frames:[],deliveries:[]};
  assert.equal(runAssessment(waiting,true).title,'等待输入');
  assert.equal(runAssessment(waiting,true).kind,'unknown');
  assert.equal(runAssessment(waiting,false).expired,true);
  assert.equal(runAssessment({...waiting,delivery:'ACKNOWLEDGED'},true).title,'首因未知');
});
