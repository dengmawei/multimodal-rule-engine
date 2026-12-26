import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import {createSSRApp,h} from 'vue';
import {renderToString} from 'vue/server-renderer';
import {index,invalid,message,oracle,runtime} from '../fixtures/window-sources.mjs';
import {readImpact,readWindow,readObservation,lookupAttempt,deliveryText,resultText} from '../../src/shared/window-evidence.js';
import {routeSearch,readRoute,primary} from '../../src/shell/routes.js';

const {context}=readImpact(message(index.pages.home),'demo');
const draft=readWindow(message(index.pages.window),context);
const diagnostic=readObservation(message(index.pages.diagnostic),context);
const expected=oracle();

test('两种分支逐帧核对独立预期，不将截止结果覆盖成新观察时间',()=>{
  for(const frame of index.timeline){
    for(const branch of ['timely','complete']){
      const data=readObservation(message(frame[branch]),context,true);
      const at=frame.atMillis/1000;
      const row=expected.find(r=>r.object===context.objectId&&Number(r.at)===at
        &&['held','cutoff'].includes(r.metric)&&r.result.startsWith(branch));
      if(!row){
        assert.equal(at,13);
        assert.equal(frame[branch],index.timeline[1].timely);
        assert.equal(data.context.observedAtMillis,index.timeline[1].atMillis);
        continue;
      }
      assert.equal(data.context.observedAtMillis,frame.atMillis);
      assert.equal(data.branch,branch.toUpperCase());
      assert.equal(data.context.startMillis,Number(row.start)*1000);
      assert.equal(data.context.endMillis,Number(row.end)*1000);
      assert.equal(data.result.unit,row.unit);
      assert.equal(data.result.value,row.value===''?null:Number(row.value));
      assert.equal(data.result.state,row.status==='WAIT'?'WAITING':'FINAL');
      assert.equal(data.result.resultRevision,row.revision==='0'?null:row.revision);
      if(row.status==='WAIT')assert.match(data.result.reason,/等待可信进度/);
      else assert.equal(data.result.resultKey,row.result);
    }
  }
});
test('同案运行向量逐事件校对采样、接管、时效、分支进度与两端确认时间',()=>{
  const vector=runtime(index.caseId),targets=runtime('targets');
  assert.equal(vector.caseVersion,index.caseVersion);
  assert.equal(vector.subjectId,context.objectId);
  assert.deepEqual(diagnostic.samples.map(s=>s.eventId),vector.samples.map(s=>s.id));
  for(const {id,raw,reading} of vector.samples){
    const s=diagnostic.samples.find(s=>s.eventId===id);
    assert.deepEqual([s.deviceId,s.value,s.sampledAtMillis,s.receivedAtMillis,s.takenOverAtMillis,
      s.validUntilMillis-s.sampledAtMillis],[reading.report.deviceId,JSON.parse(raw).properties.temperature,
      +reading.report.timestampMillis,+reading.firstReceivedAtMillis,+reading.takenAtMillis,+reading.validForMillis]);
    assert.equal(s.validUntilMillis-s.sampledAtMillis,draft.validityMillis);
  }
  const [timely,waiting,complete]=index.trialEvidence.outputs.map(key=>message(key).data);
  assert.equal(timely.cutoffMillis,+vector.timely.marker.cutoffMillis);
  assert.equal(waiting.trustedThroughMillis,null);
  assert.equal(vector.waiting.marker,undefined);
  assert.equal(complete.trustedThroughMillis,+vector.complete.marker.progressMillis);
  assert.equal(complete.finalizedAtMillis,+vector.complete.finalizedAtMillis);
  assert.equal(diagnostic.targets[0].confirmedAtMillis,+targets.confirmedA.confirmation.confirmedAtMillis);
  assert.equal(targets.unknownB.confirmation,undefined);
  assert.equal(targets.queriedB.attemptId,targets.unknownB.attemptId);
  assert.equal(message(index.delivery.after).data.confirmedAtMillis,+targets.queriedB.confirmation.confirmedAtMillis);
});
test('Vue 组件渲染合法零、缺值、失效、部分、等待、未知与拒绝',async t=>{
  const server=await createServer({cacheDir:'node_modules/.vite-window-unit',
    server:{middlewareMode:true,hmr:false},appType:'custom'});
  t.after(()=>server.close());
  const render=async(name,props)=>{
    const component=(await server.ssrLoadModule('/src/shared/'+name+'.vue')).default;
    return renderToString(createSSRApp({render:()=>h(component,props)}));
  };
  for(const [name,filter] of [['zero',/0 ℃/],['partial',/部分参与/],['expired',/读数已失效/],
      ['missing',/缺少读数/],['complete-12',/等待可信进度/]]){
    const raw=message(name),frame=readObservation(raw,raw.data.context);
    const html=await render('WindowResult',{frame});
    assert.match(html,filter);
    assert.ok(html.includes(frame.result.reason));
    assert.doesNotMatch(html,/null ℃|undefined/);
  }
  assert.match(await render('StateLabel',{state:'REJECTED'}),/已拒绝/);
  assert.match(await render('StateLabel',{state:message('publish-unknown').data.phase}),/状态未知/);
  assert.throws(()=>readImpact(message('errors/access_denied'),'demo'),{status:403});
  assert.equal(resultText({state:'OTHER',value:null}),'结果未知');
});
test('原目标查证绑定六字段、GET 空体，错号绝不替代未知',async()=>{
  const {targets}=diagnostic;
  assert.match(deliveryText([]),/尚无/);
  assert.match(deliveryText(targets),/仍有回执待核实/);
  const rows=expected.filter(r=>r.metric==='receipt');
  const original=message(index.delivery.lookup).data;
  const answer=message(index.delivery.after);
  assert.deepEqual(targets[1].original,original);
  for(const [i,item] of [...targets,answer.data].entries()){
    assert.equal(item.receipt,rows[i].status);
    assert.equal(item.original.targetId,rows[i].target);
    assert.ok(rows[i].reason.endsWith(item.original.attemptId));
    assert.equal(item.sendCount,1);
  }
  let calls=0;
  const client={call(path,method,body){
    ++calls;
    assert.equal(path,'/api/control/spaces/demo/runs/run-1/targets/B/bindings/2/effects/effect-B/attempts/B-1');
    assert.equal(method,'GET');
    assert.equal(body,null);
    return answer;
  }};
  await assert.rejects(lookupAttempt(client,context,targets[0]));
  assert.deepEqual(await lookupAttempt(client,context,targets[1]),answer.data);
  for(const key in original){
    answer.data.original={...original,[key]:'99'};
    await assert.rejects(lookupAttempt(client,context,targets[1]));
  }
  assert.equal(calls,7);
});
test('可选日历核验原空间和规范十进制修订，不把数字、前导零或标签转换成有效版本',()=>{
  const base=message('calendar');
  const source={...context,graph:base.data.graph};
  assert.equal(readWindow(base,source).calendar.publishedVersion,'5');
  assert.equal(draft.calendar,null);
  const cases=invalid().filter(item=>item.base==='calendar');
  assert.deepEqual(cases.filter(i=>i.pointer.endsWith('/publishedVersion')).map(i=>i.value),[null,'v5','05',5]);
  for(const item of cases){
    const sample=message('calendar');
    sample.data.calendar[item.pointer.split('/').at(-1)]=item.value;
    assert.throws(()=>readWindow(sample,source),item.pointer);
  }
  for(const version of ['0','9'.repeat(128)]){
    base.data.calendar.publishedVersion=version;
    assert.equal(readWindow(base,source).calendar.publishedVersion,version);
  }
});
test('三页相关上游反例和跨空间、错修订、错事件均不得展示',()=>{
  for(const item of invalid().filter(i=>/^(window|diagnostic|timely-|complete-|missing|errors\/access_denied)/.test(i.base))){
    const data=message(item.base);
    const original=data.data.context;
    const keys=item.pointer.slice(1).split('/');
    const key=keys.pop(),parent=keys.reduce((p,k)=>p[k],data);
    if(item.value==='<remove>')delete parent[key];
    else parent[key]=item.value;
    if(item.base==='errors/access_denied'){
      assert.throws(()=>readImpact(data,'demo'),{status:403,message:'ACCESS_DENIED'});
    }else if(item.base==='window')assert.throws(()=>readWindow(data,context),item.pointer);
    else assert.throws(()=>readObservation(data,item.base==='missing'?original:context,true),item.pointer);
  }
  assert.throws(()=>readImpact(message('home'),'other'));
  assert.throws(()=>readWindow(message('window'),{...context,graph:{...context.graph,graphRevision:'9'}}));
  assert.throws(()=>readObservation(message('complete-12'),context));
  for(const view of ['window','diagnostic']){
    const target={graph:'g',revision:'8',node:'n'};
    const search=routeSearch('demo',view,{...target,credential:'secret',graphWrite:true,body:'draft'});
    assert.deepEqual(readRoute(search),{space:'demo',view,...target});
    assert.equal(primary(view).id,view==='window'?'graph':'run');
    assert.throws(()=>readRoute(search+'&token=secret'));
    assert.throws(()=>routeSearch('demo',view,{graph:'g'}));
  }
});
