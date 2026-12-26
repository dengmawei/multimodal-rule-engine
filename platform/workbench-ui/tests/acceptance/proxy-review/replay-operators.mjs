import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {startJourney} from '../pump-journey/bridge.mjs';

// 只传递代理回读的绑定和来源。受控时钟、U/V/H 分区及 HTTP 目标均与管理服务隔离。
const folder=process.argv[2];
const read=async name=>JSON.parse(await readFile(join(folder,name+'.json'),'utf8'));
const [{mode,stream,points},scope,round]=await Promise.all(['directory','scope','round'].map(read));
assert.equal(round.mode, mode);
assert.equal(round.chain,'batch');
assert.deepEqual(scope.excluded,['P062']);
const expected=Array.from({length:100},(_,i)=>'P'+String(i+1).padStart(3,'0')).filter(id=>id!=='P062');
assert.deepEqual(scope.members.map(m=>m.id),expected);
assert.deepEqual(points.slice().sort(),expected.flatMap(id=>['inlet','outlet'].map(code=>
  ['D'+id.slice(1),code,'D'+id.slice(1)+'.'+code])).sort());
const worker=startJourney(mode);
try {
  const result=await worker.exchange({...scope,registeredStream:stream});
  for (const key of Object.keys(stream.ref)) assert.equal(result.stream[key].value,stream.ref[key]);
  const [a,b]=result.deliveries;
  assert.equal(a.state,'ACKNOWLEDGED');
  assert.equal(b.state,'UNKNOWN');
  const {state,...identity}=b;
  const query={...identity,operationId:mode+'-H',spaceId:stream.ref.spaceId,
    runScope:mode+'-run-H',version:'V5',ownerEpoch:'7',groupId:'GB20'};
  const answers=[await worker.exchange(query),await worker.exchange(query)];
  assert.deepEqual(answers[0],b);
  assert.deepEqual(answers[1],{...identity,state:'ACKNOWLEDGED',receiptId:'saved-B-1'});
  const receipts=await worker.finish();
  await writeFile(join(folder,'operators.json'),JSON.stringify({
    source:'controlled-clock+kafka+http',round:round.facts.round,query,result,answers,receipts
  },null,2)+'\n',{flag:'wx'});
} finally {
  worker.close();
}
