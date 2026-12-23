import test from 'node:test';
import assert from 'node:assert/strict';
import {GraphEditor} from '../../src/graph/graph-editor.js';
import {changeValidity,draftRevision,fieldChange,ruleFields} from '../../src/graph/form-model.js';
import {assertionVerdict,debugVerdict,expectedMeans,pointVerdict,templateCheck} from '../../src/graph/trial-report.js';

const node={nodeId:'assoc',packageDigest:'package',catalogGeneration:'7',operatorType:'gewu.member.association',
  configJson:'{"validForMillis":15000,"members":["P101","P102"],"groupId":"G1"}'};
function editor(){
  const result=new GraphEditor({},()=>{});
  result.install({graphId:'trial-rule',revision:'4',graph:{nodes:[node],edges:[]},editor:{},
    analysis:{status:'VALID',diagnostics:[],nodes:[{...node,normalizedConfigJson:node.configJson}],
      plan:{planFingerprint:'plan',stages:[{stageId:'s',nodeIds:['assoc']}]}}});
  return result;
}

test('同一草稿序号、原包及配置才能修改，变更不改服务修订和端口',()=>{
  const graph=editor(),base=draftRevision('plant',graph.state);
  const event=fieldChange(base,node,'validForMillis',10000);
  assert.ok(Object.isFrozen(base)&&Object.isFrozen(event));
  const patch=changeValidity('plant',graph.state,event);
  for(const wrong of [{parameter:'snapshot'},{catalogGeneration:'9'},{packageDigest:'other'},{nodeId:'copy'},
    {configJson:'{}'},{base:{...base,revision:'3'}},{base:{...base,graphId:'other'}}]){
    assert.throws(()=>changeValidity('plant',graph.state,{...event,...wrong}),/STALE/);
  }
  assert.throws(()=>changeValidity('other',graph.state,event),/STALE/);
  assert.throws(()=>changeValidity('plant',graph.state,{...event,value:Infinity}),/VALIDITY/);
  graph.edit({graph:{...graph.state.draft.graph,nodes:[{...node,configJson:patch.configJson}]}});
  assert.equal(graph.state.localRevision,1);
  assert.equal(graph.state.draft.revision,'4');
  assert.equal(graph.state.analysisCurrent,false);
  assert.equal(ruleFields(graph.state.draft.graph,null)[0].seconds,10);
  assert.throws(()=>changeValidity('plant',graph.state,event),/STALE/);
});

test('模板另存排除节点、错域、草稿修改、过期计划、覆盖缺口与未判定',()=>{
  const graph=editor();
  const summary={space:'plant',graphId:'trial-rule',graphRevision:'4',localRevision:0,planFingerprint:'plan',
    status:'PASSED',selectedNodeId:null};
  const reason=patch=>templateCheck('plant',graph.state,{...summary,...patch});
  assert.equal(reason({}),'');
  for(const wrong of [{space:'other'},{graphRevision:'3'},{graphId:'other'},{planFingerprint:'old'},
    {selectedNodeId:'assoc'},{localRevision:1},{status:'INCONCLUSIVE'},{status:'FAILED'},{status:'NOT_EVALUATED'}]){
    assert.ok(reason(wrong));
  }
  graph.state.analysis.plan.stages=[];
  assert.match(reason({}),/覆盖不足/);
  graph.edit({graph:graph.state.draft.graph});
  assert.match(reason({}),/保存/);
});

test('独立设计预期，观察不完整时零次不能判通过，已超出下界可判不符',()=>{
  const verdict=(expected,observed,complete)=>assertionVerdict({
    expectedOccurrences:expected,observedOccurrences:observed,status:'PASSED'},complete);
  assert.equal(verdict(0,0,true),'PASSED');
  assert.equal(verdict(0,0,false),'INCONCLUSIVE');
  assert.equal(verdict(0,1,false),'FAILED');
  assert.equal(verdict(null,1,true),'NOT_EVALUATED');
  assert.equal(verdict(0,null,true),'INCONCLUSIVE');
  assert.equal(verdict(1,0,false),'INCONCLUSIVE');
});

function fixture(){
  // 来自诊断设计样例的独立次数，固定捕获投影，不模拟引擎执行。
  return {session:{phase:'COMPLETED',runScope:'trial-only',operationId:'case',releaseState:'RELEASED'},
    evidence:{admitted:7,settled:7,committedFrames:12,confirmedFrames:12,heldReferences:0,releasedReferences:4},
    execution:'COMPLETED',assertionStatus:'PASSED',businessCompleteness:'COMPLETE',captureCompleteness:'COMPLETE',
    totalEffects:11,truncated:false,limitations:[],
    effects:Array.from({length:11},(_,n)=>({effectId:'capture-'+n,nodeId:'target',eventPayload:'{}'})),
    assertions:['each','change','period'].map((field,i)=>({entity:'P101',field,status:'PASSED',
      expectedOccurrences:[5,4,2][i],observedOccurrences:[5,4,2][i]}))};
}

test('P101 固定 5/4/2 回执，仅完整证据采纳服务端结论',()=>{
  const report=fixture();
  assert.equal(debugVerdict(report).status,'PASSED');
  assert.equal(debugVerdict(report,report.assertions.slice(1)).status,'INCONCLUSIVE');
  assert.equal(debugVerdict(report,report.assertions.toReversed()).status,'INCONCLUSIVE');
  for(const patch of [{truncated:true},{effects:[]},{captureCompleteness:'PARTIAL'},{evidence:null},
    {session:{...report.session,runScope:null}},{evidence:{...report.evidence,releasedReferences:null}},
    {evidence:{...report.evidence,confirmedFrames:11}},{businessCompleteness:'INCOMPLETE'},
    {execution:'RUNNING'},{limitations:['FILTERED']},{assertionStatus:'UNKNOWN'}]){
    const result=debugVerdict({...report,...patch});
    assert.equal(result.status,'INCONCLUSIVE');
  }
  assert.equal(debugVerdict({...report,assertions:[]}).status,'NOT_EVALUATED');
  report.assertions[1].observedOccurrences=3;
  assert.equal(debugVerdict(report).status,'FAILED');
  assert.equal(debugVerdict({...report,truncated:true}).status,'INCONCLUSIVE');
  report.assertions[1].observedOccurrences=5;
  assert.equal(debugVerdict({...report,truncated:true}).status,'FAILED');
});

test('均温逐条核验不接受多余目标、错成员、错误的采样位置或其他快照',()=>{
  const preview={input:{snapshot:{contentDigest:'snapshot'}},group:{members:['A'],groupId:'G',validForMillis:5000},
    output:{ruleVersion:'V3',targets:[{id:'capture',bindingRevision:'1'}]}};
  const reading={assetId:'A',position:0,sampleTime:'123',temperature:25};
  const step={position:0,reading,members:[{assetId:'A',status:'VALID',sample:reading}],complete:true,
    meanC:25,output:preview.output};
  const result={snapshotDigest:'snapshot',groupId:'G',steps:[step]};
  assert.deepEqual(expectedMeans('无,25，30 35',4),[null,25,30,35]);
  assert.throws(()=>expectedMeans('0',2));
  assert.throws(()=>expectedMeans('NaN',1));
  assert.throws(()=>expectedMeans('25.0000000000000001',1));
  assert.equal(pointVerdict(result,preview,[25],-1).status,'PASSED');
  assert.equal(pointVerdict(result,preview,[24],-1).status,'FAILED');
  assert.equal(pointVerdict(result,preview,[],-1).status,'NOT_EVALUATED');
  assert.throws(()=>pointVerdict({...result,snapshotDigest:'other'},preview,[25],-1));
  for(const patch of [{reading:{...reading,position:1}},{reading:{...reading,assetId:'B'}},
    {members:[{...step.members[0],sample:{...reading,deviceId:'other'}}]},
    {output:{...step.output,targets:[{id:'B',bindingRevision:'1'}]}},{output:null}]){
    assert.throws(()=>pointVerdict({...result,steps:[{...step,...patch}]},preview,[25],-1));
  }
});
