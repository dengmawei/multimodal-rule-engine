import assert from 'node:assert/strict';
import {pathToFileURL} from 'node:url';
import {GraphApi} from '../../src/api/graph-api.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
import {GraphEditor,fieldReferences} from '../../src/graph/graph-editor.js';
import {reviewGraph} from '../../src/graph/graph-review.js';
import {timeMode} from '../../src/graph/branch-time.js';

// 针对已保存候选做无写入回读。预期由联验方独立提供，缺少图或能力不计通过。
export async function readback(client,expected){
  const {space,graphId,revision,nodeId,actorId,graphWrite,branchTime,strictAvailable,inputs}=expected;
  const access=await client.access(space);
  assert.equal(access.actorId,actorId);
  assert.equal(access.graphWrite,graphWrite);
  const api=new GraphApi(client,space);
  const saved=await api.get(graphId);
  assert.equal(saved.revision,revision);
  const target=saved.graph.nodes.find(n=>n.nodeId===nodeId);
  assert.ok(target);
  assert.deepEqual(JSON.parse(target.configJson).branchTime,branchTime);
  assert.ok(inputs.length);
  const editor=new GraphEditor(api,()=>{});
  editor.install(saved);
  function check(analysis){
    assert.notEqual(analysis.status,'FAILED');
    const review=reviewGraph(saved.graph,analysis,fieldReferences(saved));
    const source=review.contexts.get(nodeId)?.sources.find(s=>s.timeSource===branchTime.timeSource);
    assert.ok(source);
    assert.equal(source.trusted,strictAvailable);
    const connections=source.dependencies.map(({edge,progress})=>({
      from:edge.from,to:edge.to,progress
    }));
    const byPort=(a,b)=>a.to.portId.localeCompare(b.to.portId)||a.from.nodeId.localeCompare(b.from.nodeId)
      ||a.from.portId.localeCompare(b.from.portId);
    assert.deepEqual(connections.sort(byPort),[...inputs].sort(byPort));
    const blocked=review.issues.some(i=>i.nodeId===nodeId&&i.code==='BRANCH_TIME_INVALID');
    assert.equal(blocked,branchTime.policy==='STRICT'&&!strictAvailable);
  }
  check(saved.analysis);
  if(graphWrite){
    const result=await api.preview(graphId,editor.input(editor.state.draft));
    check(result.analysis);
  }
  const after=await api.get(graphId);
  assert.equal(after.revision,revision);
  assert.equal(after.graphJson,saved.graphJson);
  assert.equal(after.editorStateJson,saved.editorStateJson);
  check(after.analysis);
  return {revision,graphWrite,mode:timeMode(branchTime),inputs:inputs.length,strictAvailable,previewed:graphWrite};
}

if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  // 仅从标准输入读取受控会话，错误不回显请求、草稿或断言中的现场参数。
  try{
    process.stdin.setEncoding('utf8');
    let data='';
    for await(const chunk of process.stdin)data+=chunk;
    const {origin,base,bearer,expected}=JSON.parse(data);
    console.log(JSON.stringify(await readback(new WorkbenchApi({origin,base,bearer}),expected)));
  }catch(error){
    console.error('图回读未通过',error.code??error.name);
    process.exitCode=1;
  }
}
