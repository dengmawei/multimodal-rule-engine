import test from 'node:test';
import assert from 'node:assert/strict';
import {checkTransfer,rollbackLimit,transferable,permits,intentFor} from '../../src/run/diagnostics.js';
import {handover} from '../transfer-fixture.mjs';

test('双分区独立接续，旧代次相同，兼容评估也不能使用单切点命令',()=>{
  const row=handover({confirmed:true});
  checkTransfer(row);
  assert.equal(rollbackLimit(row),'');
  assert.equal(transferable(row,'ROLLBACK'),false);
  const reversed=structuredClone(row);
  reversed.transfer.partitions.reverse();
  checkTransfer(reversed,row);
  const big=9007199254740993n;
  Object.assign(reversed.transfer.partitions[0],{lastPosition:String(big-1n),nextPosition:String(big),
    commitSeq:'1',stateOnly:true,acceptedNextPosition:String(big)});
  checkTransfer(reversed,row);
  assert.throws(()=>checkTransfer(row,reversed));
});

test('分区缺失、重复、状态提交未推进、接管倒挂、旧段越界及跨分区冒用均拒绝',()=>{
  for(const change of [
    t=>t.partitions.pop(),
    t=>t.partitions.push(t.partitions[1]),
    t=>t.partitions[0].nextPosition='53',
    t=>t.partitions[0].acceptedNextPosition='53',
    t=>t.segments[0].nextPosition='54',
    t=>t.segments[0].nextPosition='52',
    t=>t.segments.pop(),
    t=>t.segments[0].version='V2',
    t=>t.segments[0].partitionId='other',
    t=>t.segments[0].epoch='2',
    t=>t.segments[0].deliveries[0].state='ACKNOWLEDGED',
    t=>t.partitions[0].lastPosition=53
  ]){
    const row=handover();
    change(row.transfer);
    assert.throws(()=>checkTransfer(row,handover()));
  }
});

test('已暂存的回退遇到新未决回执、原帧未确认、目标变化或逆向不兼容均须撤销',()=>{
  const row=handover({confirmed:true});
  const t=row.transfer;
  t.partitions.pop();
  t.segments.pop();
  Object.assign(t,{commitSeq:'1',nextPosition:'54'});
  checkTransfer(row);
  const intent=intentFor(row,'ROLLBACK','reverse');
  assert.ok(permits(row,intent));
  const unknown=handover().transfer.segments[0].deliveries;
  for(const patch of [{deliveries:unknown},{transfer:{...t,deliveries:unknown}},
    {transfer:{...t,segments:[{...t.segments[0],deliveries:unknown}]}},
    {delivery:'UNKNOWN'},{commit:'UNCONFIRMED'},{ROLLBACK:{...row.ROLLBACK,to:'V2'}},
    {ROLLBACK:handover({incompatible:true}).ROLLBACK}]){
    const stale={...row,...patch};
    checkTransfer(stale);
    assert.ok(rollbackLimit(stale));
    assert.equal(permits(stale,intent),false);
  }
});
