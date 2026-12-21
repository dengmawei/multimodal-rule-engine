import test from 'node:test';
import assert from 'node:assert/strict';
import {attention,checkProjection,intentFor,label,permits,RunApi} from '../../src/run/diagnostics.js';
import {readRoute,routeSearch} from '../../src/shell/routes.js';
import {projection} from '../run-fixture.mjs';
import journal from '../../../docs/partition-journal/partition-progress.json' with {type:'json'};

test('正式运行定位绑定操作和机组，不能与样例启动混用',()=>{
  const target={operation:'op-1',group:'G1',node:'associate'};
  assert.deepEqual(readRoute(routeSearch('plant','run',target)),{...target,space:'plant',view:'run'});
  assert.throws(()=>routeSearch('plant','run',{group:'G1'}));
  assert.throws(()=>routeSearch('plant','run',{...target,runRequest:'start'}));
});
test('投影拒绝串空间、重复行、无效节点、过期代次及重复快照',()=>{
  const first=checkProjection('plant',projection());
  assert.throws(()=>checkProjection('plant',projection(),first));
  for (const change of [
    p=>p.spaceId='other',p=>p.items.push(p.items[0]),p=>p.items[0].nodeId='ghost',
    p=>p.items[0].ownerEpoch='6',p=>p.items[0].controlRevision='3',
    p=>p.items[0].history[0].members=null,p=>p.items[2].deliveries[1].receiptId=null
  ]) {
    const next=projection(2);
    change(next);
    assert.throws(()=>checkProjection('plant',next,first));
  }
  assert.equal(label('FUTURE'),'未知');
  assert.equal(label('constructor'),'未知');
});
test('交付积压独立于可见队首，旧快照保留缺省，非法计数拒绝展示',()=>{
  const snapshot=projection();
  const row=snapshot.items[2];
  assert.equal(checkProjection('plant',snapshot).items[2].deliveryBacklog,undefined);
  row.deliveryBacklog='17';
  assert.equal(checkProjection('plant',snapshot).items[2].deliveryBacklog,'17');
  for(const count of ['-1',1,'1.5']){
    row.deliveryBacklog=count;
    assert.throws(()=>checkProjection('plant',snapshot));
  }
});
test('缺失原尝试身份时不能向目标查证，未决状态保持不变',async()=>{
  const row=projection().items[2];
  const missing={...row.deliveries[0],attemptId:null};
  let reads=0;
  const api=new RunApi({call:async()=>{reads++;return {}; }},'plant');
  await assert.rejects(api.inspect(row,'deliveries',missing));
  assert.equal(reads,0);
  assert.equal(missing.state,'UNKNOWN');
});
test('等待阈值只参与排序，不影响成员有效性',()=>{
  const row=projection().items[0];
  const waiting=projection().items[2];
  assert.equal(attention(row,''),false);
  assert.equal(attention(waiting,22),true);
  assert.equal(attention(waiting,23),false);
  assert.deepEqual(row.history.map(s=>s.members[0].state),['VALID','EXPIRED','RECOVERED']);
});
test('帧与回执只读核验原代次、分区和逐目标身份，拒绝错配证明',async()=>{
  const row=projection().items[2];
  let patch={};
  const api=new RunApi({call:async(path,method)=>{
    assert.equal(method,'GET');
    const params=new URL(path,'http://localhost').searchParams;
    return {...Object.fromEntries(params),state:path.includes('/frames')?'COMMITTED':'ACKNOWLEDGED',receiptId:'receipt-A',...patch};
  }},'plant');
  for (const kind of ['frames','deliveries']) {
    const inspect=()=>api.inspect(row,kind,row[kind][0]);
    patch={};
    assert.match(await inspect(),/已/);
    for (const key of ['ownerEpoch','runScope','version','operationId','spaceId',...Object.keys(row[kind][0]).filter(k=>!['state','receiptId'].includes(k))]) {
      patch={[key]:'other'};
      await assert.rejects(inspect());
    }
  }
});
test('正式命令绑定运行门和请求，核验失败只保留未知',async()=>{
  const row=projection().items[2];
  assert.throws(()=>intentFor(row,'RESUME','req'));
  const intent=intentFor(row,'STOP','req');
  assert.equal(permits(row,intent),true);
  assert.equal(permits({...row,actions:[]},intent),false);
  assert.equal(permits({...row,controlRevision:'5'},intent),false);
  const calls=[];
  const api=new RunApi({call:async(path,method='GET')=>{
    calls.push([path,method]);
    if (method==='POST') return {...intent,action:'PAUSE',phase:'CONFIRMED'};
    throw {status:403};
  }},'plant');
  assert.equal(await api.command(intent,false),null);
  assert.equal(await api.command(intent,true),null);
  assert.deepEqual(calls,[['/api/control/spaces/plant/runs/op-3/commands','POST'],
    ['/api/control/spaces/plant/runs/op-3/commands/req','GET']]);
});
test('接管前后同序号不同帧，按日志原引用区分未知、未提交与已提交',async()=>{
  const {beforeCommit,afterCommit,lostReply,takeover}=journal;
  const {spaceId,version,runScope}=beforeCommit.original.partition;
  const row={operationId:'run-operation',groupId:'G1',runScope:runScope.value,version:version.value,
    ownerEpoch:String(takeover.newEpoch)};
  function frame(ref) {
    return {stageId:ref.partition.stageId.value,partitionId:ref.partition.partitionId.value,
      commitSeq:String(ref.commitSeq),nextPosition:String(ref.nextPosition),frameDigest:ref.frameDigest.value};
  }
  const original=frame(beforeCommit.original);
  const replacement=frame(afterCommit.lookup.requested);
  const recovered=frame(lostReply.recovered.requested);
  const read=(item,proof,state)=>new RunApi({call:async(path,method)=>{
    assert.equal(method,'GET');
    const query=new URL(path,'http://localhost').searchParams;
    assert.equal(query.get('nextPosition'),item.nextPosition);
    return {spaceId:spaceId.value,...row,...proof,state};
  }},spaceId.value).inspect(row,'frames',item);
  assert.equal(await read(original,original,beforeCommit.beforeTransfer),'仍待核实');
  assert.equal(await read(original,original,beforeCommit.afterTransfer),'原帧未提交');
  await assert.rejects(read(original,replacement,afterCommit.lookup.outcome));
  assert.equal(await read(replacement,replacement,afterCommit.lookup.outcome),'原帧已提交');
  assert.equal(await read(recovered,recovered,lostReply.recovered.outcome),'原帧已提交');
});
