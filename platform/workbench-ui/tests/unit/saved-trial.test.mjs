import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {openSavedTrial,readTrialDetail} from '../../src/preview/saved-trial.js';
import {inspectScript} from '../../src/preview/isolated-trial.js';
import {createTrialSession} from '../../src/preview/trial-session.js';

const read=name=>JSON.parse(readFileSync(new URL('../../../docs/isolated-trials/'+name+'.json',import.meta.url),'utf8'));
const tick=()=>new Promise(resolve=>setImmediate(resolve));

function fixture(){
  const plan=read('review').request.candidate;
  const {report,output}=read('window');
  const {plan:ref,sampleVersion,clockScriptId,expectationId}=report.data.trial;
  plan.data.plan=ref;
  const context={base:{space:'plant',graphId:'g',revision:'1',localRevision:23},saved:true,authorized:true};
  const material={plan:ref,unit:'℃',sampleVersion,clockScriptId,expectationId,policy:'STRICT',
    scriptDigest:'sha256:'+'3'.repeat(64),expected:output.expected,
    inputs:['P101','P102'].map(id=>({deviceId:id,businessPointId:id,fieldPath:'/value',type:'DECIMAL',unit:'℃',
      from:{nodeId:'n0',portId:'out'},to:{nodeId:'n1',portId:'in'}})),
    output:{nodeId:'n1',portId:'out'},downstream:[{nodeId:'n2',portId:'in'}],
    steps:output.trace.map(({kind,atMillis:at,source,sampledMillis:sampled,throughMillis:through},i)=>{
      if(kind==='RESTART')return {kind:'restart',at};
      if(kind==='PROGRESS')return {kind:'progress',source,through,at};
      return {kind:'sample',point:source,sampled,at,value:[10,40,30,null,20][i]};
    })};
  const detail={report:report.data,stale:false,scriptDigest:material.scriptDigest,output};
  const calls=[];
  const client={call:async(path,method,body)=>{
    calls.push({path,method,body});
    if(path.endsWith('/isolated-trial-plan'))return plan;
    if(path.endsWith('/output'))return detail;
    return report;
  }};
  return {client,context,material,detail,report,plan,calls,signal:new AbortController().signal};
}

test('保存图独立编译不混入本地编辑序号，精确脚本与报告只读回查，旧报告失效',async()=>{
  const f=fixture();
  const service=await openSavedTrial(f);
  const session=createTrialSession({...f,service,onDenied:assert.fail,requestId:()=>'request'});
  session.update(f.context);
  assert.ok(session.replace(f.material.steps));
  await session.prepare();
  session.state.command.submit();
  await tick();
  assert.equal(session.state.detail.status,'COMPLETED');
  assert.equal(session.state.rows[0].got.value,'28');
  assert.deepEqual(f.calls[1].body,read('window').trial);
  f.detail.stale=true;
  await session.readOutputs(true);
  assert.deepEqual(f.calls.map(c=>c.path.split('/plant/')[1]),[
    'graphs/g/revisions/1/isolated-trial-plan','graphs/g/isolated-trials','trial-requests/request/output',
    'trial-requests/request','trial-requests/request/output']);
  assert.equal(session.state.allowed,false);
  assert.equal(session.state.report,null);
  assert.equal(session.state.detail,null);
  assert.match(session.state.notice,/旧报告失效/);
});

test('未经授权不读计划，过期投影、异文脚本、错方向截止或进度拒绝',async()=>{
  const f=fixture();
  f.context.authorized=false;
  await assert.rejects(openSavedTrial(f));
  assert.equal(f.calls.length,0);
  f.context.authorized=true;
  const service=await openSavedTrial(f);
  const candidate=service.candidate(f.context);
  assert.throws(()=>service.resolve(f.material.plan,f.material.steps.slice(1)));
  f.context.base.localRevision++;
  assert.throws(()=>service.candidate(f.context));
  const step={kind:'cutoff',at:10000,source:'P101',through:10000};
  assert.throws(()=>inspectScript([step],candidate));
  assert.throws(()=>inspectScript([{...step,kind:'progress',at:9999}],candidate));
  f.plan.data.editSequence=23;
  await assert.rejects(openSavedTrial(f));
});

test('真实输出明细严格校验预期、顺序、脚本、状态、原号和回放轨迹',()=>{
  for(const mutate of [
    d=>d.report.reportId='other',d=>d.stale='false',d=>d.scriptDigest='sha256:'+'1'.repeat(64),
    d=>d.output.trace.reverse(),d=>d.output.trace[0].receivedMillis=5,d=>d.output.trace[0].source='other',
    d=>d.output.expected[0].value='0',d=>d.output.actual[0].value='26',d=>d.output.status='WAITING'
  ]){
    const {detail,report,material}=fixture();
    const changed=structuredClone(detail);
    mutate(changed);
    assert.throws(()=>readTrialDetail(changed,report.data,material));
  }
  const {detail,report,material}=fixture();
  detail.report.passed=false;
  detail.output.status='WAITING';
  detail.output.actual=[];
  const waiting=readTrialDetail(detail,report.data,material);
  assert.equal(waiting.detail.status,'WAITING');
  assert.deepEqual(waiting.rows,[]);
});

test('超限与繁忙可修正，同号冲突和网络不确定只查原号',async()=>{
  for(const [status,code,phase] of [[413,'TRIAL_INPUT_LIMIT','REJECTED'],[429,'TRIAL_BUSY','REJECTED'],
    [409,'REQUEST_CONFLICT','UNCONFIRMED'],[503,'TRIAL_UNAVAILABLE','UNCONFIRMED']]){
    const f=fixture();
    const service=await openSavedTrial(f);
    service.submit=async()=>{throw Object.assign(new Error(code),{status,code});};
    const session=createTrialSession({...f,service,onDenied:assert.fail});
    session.update(f.context);
    session.replace(f.material.steps);
    await session.prepare();
    session.state.command.submit();
    await tick();
    assert.equal(session.state.command.state.phase,phase);
    assert.equal(session.state.report,null);
  }
});
