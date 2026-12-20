import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import guides from '../../src/catalog/group-temperature-guide.json' with {type:'json'};

// 仅对照包服务既有导出。省略人员、请求、空间、宿主路径与运行身份，不重放任何命令。
const input=await readFile(process.argv[2]);
const {versions,decisions}=JSON.parse(input);
assert.deepEqual(versions.map(row=>row.digest).sort(),Object.keys(guides).sort());
const records=versions.map(row=>{
  const guide=guides[row.digest];
  assert.equal(row.packageId,guide.packageId);
  assert.equal(row.version,guide.packageVersion);
  assert.equal(row.operatorType,guide.operatorType);
  assert.equal(row.outcome,'SUCCEEDED');
  const actions=decisions.filter(d=>d.digest===row.digest);
  assert.ok(actions.length);
  const generation=String(actions[0].catalog_generation);
  for(const action of actions){
    assert.equal(action.operator_type,guide.operatorType);
    assert.equal(String(action.catalog_generation),generation);
    assert.ok(row.attemptId);
    assert.equal(action.validation_attempt_id,row.attemptId);
  }
  if(row.version==='1.0.0'){
    for(const held of [row.plan,row.run]){
      assert.equal(String(held.catalogGeneration),generation);
      assert.equal(held.stateAtRead,'ACTIVE');
      assert.equal(held.releasedAfterTest,true);
    }
  }
  return {packageId:row.packageId,version:row.version,digest:row.digest,generation,
    actions:actions.map(d=>d.action),planAndRunChecked:row.version==='1.0.0'};
});
const mean=records.filter(row=>row.packageId==='set-mean');
const older=mean.find(row=>row.version==='1.0.0');
const newer=mean.find(row=>row.version==='1.0.1');
assert.deepEqual(decisions.filter(d=>d.action==='RECOMMEND').map(d=>d.digest),[older.digest,newer.digest]);
assert.deepEqual(decisions.filter(d=>d.action==='RESTRICT').map(d=>d.digest),[older.digest]);
assert.equal(records.filter(row=>row.planAndRunChecked).length,4);
console.log(JSON.stringify({sourceSha256:createHash('sha256').update(input).digest('hex'),records},null,2));
