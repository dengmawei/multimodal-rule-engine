import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {checkTargets} from '../../src/graph/admission.js';
import {parsePending} from '../../src/run/rule-commands.js';
import {RunApi,transferable} from '../../src/run/diagnostics.js';
import {GraphApi} from '../../src/api/graph-api.js';

const read=name=>JSON.parse(readFileSync(new URL('../../../docs/sampling/compilation/'+name+'.json',import.meta.url)));
const plan=read('plan');
const input={graphId:'pressure',graphRevision:'7',planFingerprint:plan.planFingerprint};
const intent={...input,requestId:'publish',action:'PUBLISH',controlRevision:'3'};
const prior={instance:'RUNNING',operationId:'running'};

test('八节点冻结样本，逐分支按计划端口复核授权、修订和字段映射',()=>{
  const graph=read('draft');
  const nodes=graph.nodes.map(n=>({...n,ports:[]}));
  for(const r of plan.sampling.routes.filter(r=>r.toPort==='result')){
    const source=nodes.find(n=>n.nodeId===r.fromNode);
    let port=source.ports.find(p=>p.portId===r.fromPort);
    if(!port){
      port={portId:r.fromPort,direction:'OUTPUT',guidance:{kinds:['ROW']},fields:[]};
      source.ports.push(port);
    }
    for(const f of r.fields)port.fields.push({path:f.fieldId,type:f.type,unit:f.unit});
  }
  const targets=['point','http','summary'].map(id=>({id,objectId:'pump',spaceId:'plant',authorized:true,
    kind:id==='point'?'POINT':'HTTP',bindingRevision:'7',fields:{value:{type:'FLOAT64',unit:'MPa'}}}));
  const check=()=>checkTargets('plant',{graph,editor:{}},{nodes,plan},targets);
  assert.equal(check(),null);
  targets[1].authorized=false;
  assert.deepEqual(check().nodeIds,['http']);
  targets[1].authorized=true;
  targets[2].bindingRevision='8';
  assert.deepEqual(check().nodeIds,['summary']);
  targets[2].bindingRevision='7';
  targets[0].fields.value.unit='Pa';
  assert.deepEqual(check().nodeIds,['point']);
});

test('准入不接受异版计划、跨阶段成功或同时报告缺绑的成功响应',async()=>{
  const decision={code:'STARTABLE',trafficWarning:true,nodeIds:[],added:[],removed:[],missing:[],bindingChanges:[]};
  const response={...input,phase:'START',decision};
  let value=response;
  const api=new GraphApi({checked:(work,check)=>Promise.resolve(work).then(check),call:()=>value},'plant');
  const run=()=>api.admission('START',input);
  assert.equal(await run(),decision);
  for(const patch of [{graphRevision:'8'},{planFingerprint:'other'},{phase:'PUBLISH'},
    {decision:{...decision,code:'PUBLISHABLE'}},{decision:{...decision,missing:['P001']}}]){
    value={...response,...patch};
    await assert.rejects(run);
  }
});

test('发布确认不能改变运行归属，运维回执只认原实例和预期状态',async()=>{
  const api=new RunApi({call:()=>receipt},'plant');
  const publish={...intent,phase:'CONFIRMED',revision:'4',instance:'RUNNING',effectiveOperation:'running'};
  let receipt=publish;
  assert.equal((await api.command(intent,true,null,prior)).phase,'CONFIRMED');
  for(const patch of [{instance:'IDLE'},{effectiveOperation:'other'},{revision:'5'}]){
    receipt={...publish,...patch};
    assert.equal(await api.command(intent,true,null,prior),null);
  }
  const pause={operationId:'op',runScope:'op',ownerEpoch:'1',version:'v1',controlRevision:'5',requestId:'p',action:'PAUSE'};
  const paused={...pause,phase:'CONFIRMED',revision:'6',instance:'PAUSED',effectiveOperation:'op'};
  for(const patch of [{instance:'RUNNING'},{effectiveOperation:'other'},{revision:null}]){
    receipt={...paused,...patch};
    assert.equal(await api.command(pause,true),null);
  }
  assert.equal(transferable({instance:'RUNNING',actions:'ACTIVATE',version:'v1',latestVersion:'v2',
    transfer:{},ACTIVATE:{from:'v1',to:'v2',affected:[]}},'ACTIVATE'),false);
});

test('拒绝必须明确，网关故障、查证失权或自相矛盾的回执均保持未决',async()=>{
  const error={status:503,code:'CONTROL_REVISION_CONFLICT'};
  const api=new RunApi({call(){throw error;}},'plant');
  assert.equal(await api.command(intent,false),null);
  error.status=409;
  assert.equal((await api.command(intent,false)).phase,'REJECTED');
  assert.equal(await api.command(intent,true),null);
  error.status=403;
  assert.equal(await api.command(intent,true),null);
  const result={...intent,phase:'REJECTED',reason:'WAITING_CAPACITY'};
  const lookup=new RunApi({call:()=>result},'plant');
  assert.match((await lookup.command(intent,true)).message,/手动重试/);
  result.revision='4';
  assert.equal(await lookup.command(intent,true),null);
});

test('本地未决记录只按原图或原运行恢复，拒绝损坏的修订与身份',()=>{
  const raw=JSON.stringify({intent,prior});
  assert.deepEqual(parsePending(raw,'pressure',null).intent,intent);
  for(const [graph,operation] of [['other',null],['pressure','run']])
    assert.throws(()=>parsePending(raw,graph,operation));
  for(const patch of [{requestId:'../other'},{graphRevision:'x'},{planFingerprint:'other'},{action:'ACTIVATE'}])
    assert.throws(()=>parsePending(JSON.stringify({intent:{...intent,...patch},prior}),'pressure',null));
});
