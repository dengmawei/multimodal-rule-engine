import assert from 'node:assert/strict';
import test from 'node:test';
import {DebugApi} from '../../src/api/debug-api.js';
import {buildFixture} from '../../src/graph/debug-fixture.js';

const digest = 'sha256:'+'0'.repeat(64);
const view = {sessionId:'session-a',requestId:'request',graphId:'graph',graphRevision:'1',phase:'CREATED',
  snapshotDigest:digest,planFingerprint:digest,fixtureDigest:digest,specDigest:digest,
  version:0,driverCursor:0,operationId:null,runScope:null,waitReason:null,releaseState:'NOT_ACQUIRED'};
function client(row) {
  return new DebugApi({call:async () => row,checked:async (work,validate) => validate(await work)},'space');
}
test('debug session operations validate receipt and report identity before exposing fields', async () => {
  const command = {commandId:'step',expectedVersion:0};
  await assert.rejects(client(view).action({...view,sessionId:'session-b'},'advance',command),/RESPONSE_INVALID/);
  await assert.rejects(client({session:view}).report({...view,graphRevision:'3'}),/RESPONSE_INVALID/);
  await assert.rejects(client({...view,version:1.5}).lookup('session-a',false),/RESPONSE_INVALID/);
  await assert.rejects(client({...view,requestId:'other'}).create('request',{
    graphId:'graph',graphRevision:'1',planFingerprint:digest}),/RESPONSE_INVALID/);
});
test('fixture refuses numeric rounding and preserves original event and tagged value text',() => {
  const fields = {partitions:'D1, D2',start:'0',end:'2000',clock:'',limit:'20'};
  const event = '{"large":9223372036854775807}';
  const steps = [{id:'a',kind:'DATA',partition:'D1',event},{id:'w',kind:'WATERMARK',partition:'D1',millis:'1000'}];
  const expected = [{recordKind:'sample',entity:'D1',field:'reading',taggedValue:'{"kind":"decimal","data":{"value":"12.00"}}',occurrences:'1'}];
  const fixed = buildFixture(fields,steps,expected);
  assert.equal(fixed.steps[0].event,event);
  assert.equal(fixed.expected[0].taggedValue,expected[0].taggedValue);
  assert.deepEqual(fixed.partitions,['D1','D2']);
  assert.throws(()=>buildFixture({...fields,start:'9007199254740993'},steps,[]),/精确/);
  assert.throws(()=>buildFixture(fields,[{...steps[1],millis:''}],[]),/步骤时间/);
});
