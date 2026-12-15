import test from 'node:test';
import assert from 'node:assert/strict';
import {LatestRead} from '../../src/catalog/latest-read.js';
test('a late report or history page cannot replace the latest selection or append twice',async()=>{
  const lane=new LatestRead();let a,b,view=[],errors=[];
  const first=lane.run(()=>new Promise(resolve=>a=resolve),value=>view.push(value),e=>errors.push(e));
  const second=lane.run(()=>new Promise(resolve=>b=resolve),value=>view.push(value),e=>errors.push(e));
  b('new');await second;a('old');await first;assert.deepEqual(view,['new']);assert.deepEqual(errors,[]);
});
test('selection change invalidates old data and late errors',async()=>{
  const lane=new LatestRead();let fail;let view=null,error=null;
  const pending=lane.run(()=>new Promise((yes,no)=>fail=no),v=>view=v,e=>error=e);lane.invalidate();fail(new Error('old'));await pending;
  assert.equal(view,null);assert.equal(error,null);
});
