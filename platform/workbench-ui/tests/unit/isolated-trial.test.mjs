import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {scenario} from '../fixtures/trial-sources.mjs';
import {message} from '../fixtures/window-sources.mjs';
import {bindTrial,compareOutputs,explainPlan,inspectScript,readCandidate,readReport,trialTransport}
  from '../../src/preview/isolated-trial.js';
import {createTrialSession} from '../../src/preview/trial-session.js';

const tick=()=>new Promise(resolve=>setImmediate(resolve));
function start(options={}){
  const {context,resolved,rows}=scenario();
  const owner=new AbortController();
  const calls=[];
  const service={
    resolve:async()=>resolved,
    submit:async()=>message('report'),
    lookup:async()=>message('report'),
    outputs:async({reportId,actualOutputId})=>({reportId,actualOutputId,rows}),
    ...options
  };
  const session=createTrialSession({service,signal:owner.signal,requestId:()=>'trial-1',onDenied:()=>calls.push('denied')});
  session.update(context);
  assert.ok(session.replace(resolved.steps));
  return {session,state:session.state,context,resolved,owner,calls};
}

test('计划预览读取准入模块原件，逐项核验能力、依赖与图身份',()=>{
  const raw=readFileSync(new URL('../../../execution-plan/src/test/resources/operator-admission/v1/preview.json',import.meta.url),'utf8');
  const graph={spaceId:'plant',graphId:'energy',graphRevision:'1'};
  const data=explainPlan(JSON.parse(raw),{graph,previewId:'preview',editSequence:1});
  assert.deepEqual(data.requiredCapabilities,['KEYED_STATE_V1','MANAGED_CALLBACKS_V2.EVENT.DUAL.WINDOW']);
  assert.match(data.explanation,/等待可信事件进度/);
  assert.equal(data.plan.resourceSnapshotId,'snapshot');
  const {context}=scenario();
  assert.equal(readCandidate(context).inputs[0].to.nodeId,'window');
  for(const change of [
    c=>c.base.revision='7',c=>c.base.localRevision++,c=>c.preview.data.previewId='old',
    c=>c.plan.data.plan.packageDigest='old',c=>c.analysis.plan.planFingerprint='old',
    c=>c.plan.data.requiredCapabilities=[],c=>c.preview.data.draft.inputs[0].to.portId='',
    c=>c.preview.data.draft.graph.spaceId='other',c=>c.plan.formatVersion=1
  ]){
    const bad=structuredClone(context);
    change(bad);
    assert.throws(()=>readCandidate(bad));
  }
});

test('迟到、同刻、缺测、零值、各来源水位及重启保持输入顺序，拒绝倒退和正式动作',()=>{
  const {context,resolved:{steps}}=scenario();
  context.sources.push({sourceId:'two',trusted:true},{sourceId:'three',trusted:false});
  const candidate=readCandidate(context);
  const tail=[{kind:'restart',at:13000},{kind:'progress',at:13000,source:'two',through:0}];
  const result=inspectScript([...steps,...tail],candidate);
  assert.equal(result.clock,13000);
  assert.deepEqual([...result.progress],[['source-1',10000],['two',0]]);
  assert.equal(steps[4].sampled,5000);
  for(const value of [null,0])inspectScript([{...steps[0],value}],candidate);
  for(const step of [
    {...steps[0],value:NaN,at:13000},{...steps[0],at:13000,point:'other'},
    {...steps[5],through:9999},{...steps[5],source:'three'},
    {kind:'clock',at:12999},{kind:'clock',at:13000.5},{kind:'send',at:13000},
    {kind:'restart',at:13000,target:'A'}
  ])assert.throws(()=>inspectScript([...steps,...tail,step],candidate));
});

test('双场景独立 CSV 对照，差异、缺行、多行、等待、零及重复行',()=>{
  for(const alarm of [false,true]){
    const {context,resolved,rows}=scenario(alarm);
    assert.ok(bindTrial(readCandidate(context),resolved.steps,resolved,'test'));
    assert.ok(compareOutputs(resolved.expected,rows).every(r=>r.match));
    const actual=[...rows.slice(1),{...rows[0],key:'extra'}];
    assert.equal(compareOutputs(resolved.expected,actual).filter(r=>!r.match).length,2);
    assert.throws(()=>compareOutputs(rows,[...rows,rows[0]]));
  }
  const wait=scenario().rows[1];
  assert.equal(compareOutputs([wait],[{...wait,value:0}])[0].match,false);
});

test('命令与 v2 原件一致，错脚本、串报告、错包和正式目标均拒绝',()=>{
  const {context,resolved}=scenario();
  const candidate=readCandidate(context);
  const trial=bindTrial(candidate,resolved.steps,resolved,'trial-1');
  assert.deepEqual(trial,message('trial').data);
  assert.throws(()=>bindTrial(candidate,resolved.steps.slice(1),resolved,'trial-1'));
  assert.deepEqual(readReport(message('report'),trial),message('report').data);
  for(const change of [
    t=>t.request.base.graphRevision='7',t=>t.request.requestId='other',t=>t.request.action='START',
    t=>t.outputMode='REAL',t=>t.plan.packageDigest='other',t=>t.plan.resourceSnapshotId='other',
    t=>t.plan.planFingerprint='other',t=>t.sampleVersion='x',t=>t.clockScriptId='x',t=>t.expectationId='x',
    t=>t.targets=[]
  ]){
    const response=message('report');
    change(response.data.trial);
    assert.throws(()=>readReport(response,trial));
  }
  const calls=[];
  const transport=trialTransport({call:(...args)=>calls.push(args)});
  assert.throws(()=>transport.submit({...trial,outputMode:'REAL'}));
  transport.submit(trial);
  transport.lookup(trial.request);
  assert.deepEqual(calls,[
    ['/api/workbench/spaces/demo/graphs/temperature/isolated-trials','POST',message('trial'),undefined,{timeoutMillis:110_000}],
    ['/api/workbench/spaces/demo/trial-requests/trial-1','GET',null,undefined]
  ]);
});

test('未知、查无记录及异文报告只查同号；变更后仍查原请求且不复用旧报告',async()=>{
  const sent=[],checks=[];
  const {session,state,context,resolved}=start({
    submit:async trial=>{sent.push(trial);return message('trial-unknown');},
    lookup:async request=>{
      checks.push(request);
      if(checks.length===1)throw new Error('404');
      const response=message('report');
      if(checks.length===2)response.data.trial.clockScriptId='other';
      return response;
    }
  });
  await session.prepare();
  const command=state.command;
  command.submit();command.submit();
  await tick();
  for(let i=0;i<2;i++){
    assert.equal(command.state.phase,'UNCONFIRMED');
    assert.equal(session.replace([]),undefined);
    await session.prepare();
    command.verify();
    await tick();
  }
  context.base.revision='9';
  session.update(context);
  assert.equal(state.allowed,false);
  command.verify();
  await tick();
  assert.equal(command.state.phase,'CONFIRMED');
  assert.deepEqual(sent,[message('trial').data]);
  assert.deepEqual(checks,Array(3).fill(message('trial-lookup').data));
  assert.equal(state.report,null);
  assert.match(state.notice,/失效/);
  assert.equal(resolved.steps.length,6);
});

test('观察、布局和节点切换保留证据，样本、修订、未保存编辑和计划变更失效',async()=>{
  for(const change of [
    ({session})=>session.replace([]),
    ({context})=>context.base.localRevision++,
    ({context})=>context.saved=false,
    ({context})=>context.base.revision='9',
    ({context})=>context.plan.data.plan.resourceSnapshotId='assets-4'
  ]){
    const testCase=start();
    const {session,state,context}=testCase;
    await session.prepare();
    state.command.submit();
    await tick();
    assert.equal(state.rows.length,4);
    session.observe(3);
    context.preview.data.draft.editorStateJson='{}';
    session.update({...context,selected:'other'});
    assert.equal(state.position,3);
    assert.equal(state.report.reportId,'trial-report-1');
    change(testCase);
    session.update(context);
    assert.equal(state.report,null);
    assert.equal(state.rows.length,0);
    assert.match(state.notice,/失效/);
  }
});

test('实际输出串号只重读；迟到读取不能覆盖新修订或已退出会话',async()=>{
  let done;
  let reads=0;
  const {state,session,context,owner}=start({outputs:async()=>{
    if(!reads++)return {reportId:'other'};
    return new Promise(resolve=>done=resolve);
  }});
  await session.prepare();
  state.command.submit();
  await tick();
  assert.match(state.error,/重读/);
  const reading=session.readOutputs();
  session.update({...context,saved:false});
  done({...message('report').data,rows:scenario().rows});
  await reading;
  assert.deepEqual(state.rows,[]);
  owner.abort();
  assert.equal(state.candidate,null);
  assert.equal(state.closed,true);
});

test('撤权清除受限数据，失配脚本不提交，切换空间丢弃未决解析',async()=>{
  for(const service of [
    {resolve:async()=>{throw {status:401};}},
    {submit:async()=>{throw {status:403};}},
    {submit:async()=>message('errors/access_denied')},
    {outputs:async()=>{throw {status:403};}}
  ]){
    const {session,state,calls}=start(service);
    await session.prepare();
    state.command?.submit();
    await tick();
    assert.deepEqual(calls,['denied']);
    assert.equal(state.candidate,null);
    assert.equal(state.command,null);
    assert.deepEqual(state.steps,[]);
  }
  const {session,state,context,resolved}=start();
  resolved.steps.pop();
  await session.prepare();
  assert.equal(state.command,null);
  assert.match(state.error,/未提交/);
  const pending=session.prepare();
  context.base.space='other';
  session.update(context);
  await pending;
  assert.equal(state.closed,true);
  assert.equal(state.command,null);
});
