import assert from 'node:assert/strict';
import {existsSync,readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';
import {createHash} from 'node:crypto';

const root=process.argv[2]??fileURLToPath(new URL('../../review/isolated-trial/canvas/',import.meta.url));
const panels=process.argv[3]==='--panels';
const csv=new URL('../../../../docs/pump-samples/v2/unit-temperature-late-reading.csv',import.meta.url);
const business=readFileSync(csv,'utf8').trim().split(/\r?\n/).slice(1).map(row=>row.split(','))
  .filter(row=>row[3]==='U01'&&row[4]==='held'&&row[9]==='business'&&row[12]==='FINAL');
for(const name of ['missing','timely','strict']){
  const read=file=>JSON.parse(readFileSync(join(root,name,file+'.json'),'utf8'));
  const {created,receipt,status,graph,oldRevision,located,readbackMatched,calls,runs,localChangeInvalidated,revocationChecked}=read('result');
  const proof=read('isolation');
  const id=created.graphId;
  assert.equal(proof.graph,id);
  assert.equal(receipt.graphId,id);
  assert.deepEqual([created.resultRevision,receipt.expectedRevision,receipt.phase,receipt.resultRevision],
    ['0','0','COMMITTED','1']);
  assert.deepEqual([status,receipt.analysisState,oldRevision,located,readbackMatched],['PARTIAL','PARTIAL',409,'window.in',true]);
  assert.ok(proof.saveUnchanged&&proof.snapshotUnchanged&&proof.directoryUnchanged&&proof.heldUnchanged);
  const rootPath='/api/workbench/spaces/plant',path=rootPath+'/graphs/'+id;
  const request=(suffix,method='GET')=>calls.filter(c=>c.path===suffix&&c.method===method).map(c=>c.status);
  if(panels){
    // 在新演练目录用完整代理日志，归档仅保留非 GET 的路径和状态，避免提交环境信息。
    const log=join(root,name,'logs','access.log');
    const writes=existsSync(log)?readFileSync(log,'utf8').trim().split(/\r?\n/).map(line=>{
      const [,method,path,status]=line.match(/"([A-Z]+) ([^ ]+) HTTP[^ ]* (\d+) /);
      return {method,path,status:Number(status)};
    }).filter(row=>row.method!=='GET'):read('proxy-writes');
    assert.deepEqual(writes,calls.filter(row=>row.method!=='GET'));
    assert.ok(writes.every(row=>row.method==='POST'&&[rootPath+'/graphs',path+'/scenario-forms',
      path+'/plan-preview',path+'/saves',path+'/isolated-trials'].includes(row.path)));
  }
  assert.deepEqual(request(path+'/saves','POST'),[200]);
  assert.ok(request(path+'/revisions/1').includes(200));
  assert.equal(proof.reports,runs.length);
  const plans=request(path+'/revisions/1/isolated-trial-plan');
  if(name==='missing'){
    assert.deepEqual(plans,[409]);
    assert.deepEqual(request(path+'/isolated-trials','POST'),[]);
    assert.equal(runs.length,0);
    assert.ok(!graph.nodes.some(n=>n.nodeId==='source'));
    console.log(name,id,'409, no trial');
    continue;
  }

  assert.deepEqual(plans,panels?[403,200,200,200,200,403]:[200,200,200,200,403]);
  assert.deepEqual(request(path+'/isolated-trials','POST'),[200,200]);
  assert.equal(proof.heldCount,3);
  assert.equal(proof.formalCheck,'GRAPH_PLAN_NOT_VALID');
  assert.ok(revocationChecked&&localChangeInvalidated);
  assert.deepEqual(graph.terminals,[{nodeId:'equal',portId:'out',mode:'DISCARD_AUDITED'}]);
  assert.equal(graph.nodes.find(n=>n.nodeId==='source').operatorType,'test.window-reading');
  const {scriptJson,plan}=read('script');
  const digest='sha256:'+createHash('sha256').update(scriptJson).digest('hex');
  const strict=name==='strict';
  if(panels){
    const {checks}=read('result');
    assert.equal(checks.denied,'ACCESS_DENIED');
    assert.equal(checks.windowEdit,2);
    assert.equal(checks.savedEdit,strict?4:2);
    assert.equal(checks.outputRoundTrips,2);
    assert.deepEqual(request(rootPath+'/output-targets'),strict?[200,200,200,200]:[200,200]);
    for(const nodeId of ['window','equal']){
      const config=JSON.parse(graph.nodes.find(node=>node.nodeId===nodeId).configJson);
      assert.equal(config.coveragePercent,75);
      assert.equal(config.policy,strict?'STRICT':'TIMELY');
    }
    if(strict){
      assert.deepEqual(checks.targets,[{id:'window-mean',bindingRevision:'3'}]);
      assert.equal(checks.publicationPanel.nodeId,'equal');
      assert.equal(checks.publicationPanel.portId,'out');
      assert.deepEqual(checks.publicationPanel.selections[0].fields,{mean:'mean'});
      assert.equal(checks.rotated,'SCENARIO_TRIAL_PLAN_CHANGED');
    }else{
      assert.deepEqual(checks.targets,[]);
      assert.equal(checks.publicationPanel,undefined);
    }
  }
  const expected=business.filter(row=>row[5]===(strict?'complete-10':'timely-10'))
    .map(row=>({atMillis:Number(row[8])*1000,value:String(Number(row[10]))}));
  assert.equal(expected.length,1);
  assert.deepEqual(JSON.parse(scriptJson).expected,expected);
  assert.deepEqual(plan.graph,{spaceId:'plant',graphId:id,graphRevision:'1'});
  assert.equal(runs.length,2);
  assert.notEqual(runs[0].report.reportId,runs[1].report.reportId);
  assert.notEqual(runs[0].output.namespace,runs[1].output.namespace);
  for(const [index,{report,output,scriptDigest,stale}] of runs.entries()){
    assert.ok(!stale&&report.passed);
    assert.equal(scriptDigest,digest);
    assert.equal(report.trial.outputMode,'ISOLATED');
    assert.deepEqual(report.trial.plan,plan);
    const lookup=rootPath+'/trial-requests/'+report.trial.request.requestId;
    assert.deepEqual(request(lookup),index?[200,403]:[200]);
    assert.deepEqual(request(lookup+'/output'),[200,200]);
    assert.equal(output.status,'COMPLETED');
    assert.deepEqual(output.actual,expected);
    assert.deepEqual(output.trace.filter(t=>t.kind==='RESTART').map(t=>t.atMillis),[9000]);
    assert.equal(output.trace.filter(t=>t.decision==='LATE').length,strict?0:1);
  }
  console.log(name,id,expected,'two isolated reports, revoked, formal run denied');
}
