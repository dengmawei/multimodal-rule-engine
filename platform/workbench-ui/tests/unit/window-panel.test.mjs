import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {windowFixture} from '../fixtures/window-panel.mjs';
import {oracle} from '../fixtures/window-sources.mjs';
import {checkPanel,readPanel,sameWindow,sampled,weighted,changeSet,windowPlan} from '../../src/graph/window/window-config.js';
import {previewSample} from '../../src/graph/window/sample-preview.js';

function scenario(change={}){
  const panel=windowFixture(change);
  const {form,time}=readPanel(panel);
  const {binding}=panel;
  const [early,late]=binding.scripts;
  return {form,binding,panel,early,late,time,
    check:()=>checkPanel(form,time,binding,panel.sources,panel.time),
    run:(policy='TIMELY',at=13000,index=0)=>previewSample(binding,form,late,policy,at,index)};
}

test('同一工作台草稿的按时与迟到向量逐泵对照独立预期',()=>{
  const normal=readFileSync(new URL('../../../docs/pump-samples/v2/unit-temperature-on-time.csv',import.meta.url),'utf8')
    .trim().split(/\r?\n/);
  const columns=normal.shift().split(',');
  const expected=normal.map(line=>Object.fromEntries(line.split(',').map((v,i)=>[columns[i],v])));
  for(const method of [weighted,sampled]){
    const {form,binding,early,late,check}=scenario({method});
    assert.equal(check(),null);
    for(const [script,rows] of [[early,expected],[late,oracle()]]){
      for(const policy of ['TIMELY','STRICT']){
        const result=previewSample(binding,form,script,policy,script.steps.at(-1));
        const matches=rows.filter(row=>row.metric===(method===weighted?'held':'samples')&&
          row.status==='FINAL'&&row.result===(policy==='TIMELY'?'timely-10':'complete-10'));
        assert.equal(matches.length,3);
        assert.deepEqual([...result.members.map(m=>m.mean),result.value],matches.map(row=>Number(row.value)));
        assert.equal(result.participating,2);
        assert.equal(result.revision,1);
      }
    }
  }
});

test('及时定稿后 t5 不改写，严格分支需要进度与全员交接，缺一不可',()=>{
  const {run,late}=scenario();
  assert.equal(run('TIMELY',10000).value,26);
  assert.equal(run('TIMELY',12000).value,26);
  assert.match(run().rows.at(-1).reason,/标记后/);
  assert.equal(run('STRICT',12000).value,null);
  assert.equal(run('STRICT').value,28);
  assert.deepEqual(run('STRICT').members[0].segments.map(s=>[s.from,s.to,s.value]),
    [[0,5000,10],[5000,9000,20],[9000,10000,30]]);
  late.boundaries.STRICT.completedAtMillis=14000;
  assert.match(run('STRICT').reason,/交接/);
  assert.equal(run('STRICT').value,null);
  assert.equal(run('STRICT',14000).value,28);
  late.boundaries.STRICT.trustedThroughMillis=9999;
  assert.equal(run('STRICT',14000).value,null);
});

test('同刻在截止标记两侧的接管不同，冲突序号不出结果',()=>{
  const {run,late}=scenario();
  late.readings.at(-1).takenAtMillis=10000;
  assert.equal(run().value,26);
  late.boundaries.TIMELY.markerSeq=6;
  assert.equal(run().value,28);
  late.boundaries.TIMELY.markerSeq=5;
  assert.match(run().reason,/冲突/);
});

test('时间覆盖与成员门槛独立，按原始毫秒比较，实际参与者等权',()=>{
  const {binding,form,run}=scenario();
  binding.inputs[1].validityMillis=5000;
  assert.equal(run('STRICT').value,null);
  form.minimumMembers=1;
  assert.equal(run('STRICT').value,16);
  assert.equal(run('STRICT').participating,1);
  form.minimumMembers=2;
  form.minimumCoveragePercent=50;
  assert.equal(run('STRICT').value,28);
  assert.equal(run('STRICT').incomplete,1);
  binding.inputs[1].validityMillis=4999;
  assert.equal(run('STRICT').value,null);
  form.method=sampled;
  form.minimumSamples=2;
  assert.equal(run('STRICT').value,null);
  form.minimumMembers=1;
  assert.equal(run('STRICT').value,20);
});

test('跨窗不续期，窗尾不计，合法零不变缺失，首条不反填，同刻接替不重叠',()=>{
  const {late,run,form}=scenario({minimumCoveragePercent:0,minimumMembers:1});
  late.readings[0].sampledAtMillis=-10000;
  late.readings[0].value=0;
  late.readings[2].sampledAtMillis=10000;
  assert.equal(run().members[0].covered,5000);
  assert.equal(run().members[0].mean,0);
  form.method=sampled;
  assert.equal(run().members[0].mean,null);
  assert.equal(run().value,40);
  form.method=weighted;
  late.readings[0].sampledAtMillis=2000;
  late.readings[2].sampledAtMillis=2000;
  assert.equal(run().members[0].covered,8000);
  assert.equal(run().members[0].mean,30);
  late.observationStartMillis=1;
  assert.match(run().reason,/首窗/);
});

test('过程刷新共享起止，替换贡献，最终版即使数值不变仍出新版',()=>{
  const {run,late}=scenario({refreshMillis:3000});
  for(const index of [1,2,3]){
    const frame=run('TIMELY',index*3000,index);
    assert.equal(frame.revision,index);
    assert.equal(frame.participating,2);
    assert.equal(frame.value,25);
    assert.equal(frame.duration,index*3000);
  }
  assert.equal(run().revision,4);
  assert.equal(run().participating,2);
  assert.equal(run().value,26);
  late.readings[2].value=10;
  assert.equal(run().value,25);
  assert.equal(run().revision,4);
});

test('样本不得跨对象、资源、窗口或字段使用，空窗不输出零均值',()=>{
  for(const diff of [{groupId:'U02'},{snapshotId:'other'},{endMillis:9000},{fieldPath:'/pressure'},{unit:'K'}]){
    const {run,late}=scenario();
    Object.assign(late,diff);
    assert.match(run().reason,/没有匹配/);
    assert.equal(run().rows.length,0);
  }
  const {run,late}=scenario({minimumCoveragePercent:0});
  late.readings=[];
  assert.equal(run().value,null);
  assert.equal(run().participating,0);
});

test('同名、等长错窗或不同指标、关系、策略、共同截至均拒绝，定位端口',()=>{
  const {binding,check}=scenario();
  const {inputs,scripts,...window}=binding;
  inputs[0].window=window;
  inputs[1].window=window;
  assert.equal(check(),null);
  for(const diff of [{startMillis:1,endMillis:10001},{anchorMillis:5},{policy:'STRICT'},{waitMillis:'1'},{branchId:'other'},
    {timeSource:'FIRST_RECEIPT'},{method:sampled},{type:'INT64'},{unit:'K'},{fieldPath:'/other'},{snapshotId:'old'},
    {groupId:'other'},{stage:'PROCESS'},{throughMillis:8000}]){
    inputs[1].window={...window,...diff};
    assert.equal(sameWindow(window,inputs[1].window),false);
    assert.equal(check().input.toPort,'D2');
  }
  delete inputs[1].window;
  assert.equal(check().input.toPort,'D2');
});

test('上游切换、失去时效与进度、重复成员不能沿用旧依据',()=>{
  const {binding,panel,check,form,time}=scenario();
  const second=binding.inputs[1];
  second.validityMillis=null;
  assert.match(check().message,/有效期/);
  form.method=sampled;
  assert.equal(check(),null);
  time.policy='STRICT';
  time.waitMillis='5000';
  panel.time.sources[0].trusted=false;
  assert.match(check().message,/可信进度/);
  panel.time.sources[0].trusted=true;
  panel.sources[0].unit='K';
  assert.match(check().message,/单位/);
  panel.sources[0].unit='℃';
  second.deviceId='D1';
  assert.match(check().message,/重复/);
});

test('旧修订、换包、跨空间、旧解析和不安全数值不可回读，差量不含样本或其他参数',()=>{
  for(const mutate of [p=>p.base.localRevision++,p=>p.base.revision='9',p=>p.base.space='other',
    p=>p.proof.packageDigest='other',p=>p.binding.validationAttempt='stale',p=>p.node.configJson='{"a":9007199254740993}']){
    const panel=windowFixture();
    mutate(panel);
    assert.equal(readPanel(panel),null);
  }
  const {form}=scenario();
  assert.deepEqual(changeSet({...form,method:sampled,scenario:1,branchTime:{}},form),{method:sampled});
  assert.deepEqual(changeSet({...form,method:sampled,minimumCoveragePercent:''},form),{method:sampled});
  for(const change of [{windowMillis:0},{refreshMillis:10000},{minimumMembers:3},{minimumCoveragePercent:101},
    {method:sampled,minimumSamples:0},{method:'OTHER'}])assert.ok(scenario(change).check());
});

test('计划预览只认当前编辑序号、请求、资源、包与原配置，拒绝跨修订或越权回执',()=>{
  const {binding,node}=windowFixture();
  const preview=windowPlan(binding,node);
  assert.match(preview.explanation,/有效时长/);
  assert.ok(preview.requiredCapabilities.includes('PREVIOUS_VALUE'));
  for(const change of [p=>p.base.localRevision++,p=>p.configJson='{}',p=>p.editSequence++,p=>p.previewId='other',
    p=>p.response.data.scope='other',p=>p.response.data.plan.graph.graphRevision='7',
    p=>p.response.data.plan.packageDigest='old',p=>p.response.data.plan.resourceSnapshotId='other',
    p=>p.response.data.plan.planFingerprint='invalid']){
    const copy=structuredClone(binding);
    change(copy.preview);
    assert.equal(windowPlan(copy,node),null);
  }
  const denied=windowFixture();
  denied.binding.preview.response={kind:'error',data:{code:'ACCESS_DENIED'}};
  assert.equal(readPanel(denied),null);
});
