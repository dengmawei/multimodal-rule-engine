import assert from 'node:assert/strict';
import {pathToFileURL} from 'node:url';
import {resolve} from 'node:path';
import {draftPatch,reviewOutputs} from '../../src/graph/outputs/output-model.js';
import {pressureProfiles,meterProfiles} from '../fixtures/publication-sample.js';

// 读指定候选图编辑器，独立复核输出引用。只传递本次映射的公共字段，不给其他节点追加发布角色。
const root = resolve(process.argv[2] ?? 'src');
const {reviewGraph} = await import(pathToFileURL(resolve(root,'graph/graph-review.js')));
const {fieldReferences,withReferences} = await import(pathToFileURL(resolve(root,'graph/graph-editor.js')));
for (const [ctx,expected] of [[pressureProfiles(),5],[meterProfiles(),3]]) {
  const {graph,analysis} = ctx;
  const {blocked,rows} = reviewOutputs(ctx);
  assert.equal(blocked,false);
  let editor = {};
  for (const row of rows) {
    const {sources,configJson} = draftPatch(ctx,row,row.config,row.intent);
    row.node.configJson = configJson;
    const refs = sources.map(({name,path,key}) => ({
      parameter:name,fieldId:path,key,nodeId:row.source.nodeId,portId:row.source.portId,toPort:'result'
    }));
    editor = withReferences({graph,editor},row.node,refs);
  }
  const references = fieldReferences({graph,editor});
  assert.equal(references.length,expected);
  assert.deepEqual(reviewGraph(graph,analysis,references).issues,[]);
  analysis.nodes[0].ports[0].fields[0].unit='Pa';
  const invalid = reviewGraph(graph,analysis,references).issues;
  const ids = invalid.filter(r=>r.code==='FIELD_REFERENCE_INVALID').map(r=>r.nodeId);
  assert.deepEqual(ids,rows.filter(r=>r.config.fields.some(f=>f.source===analysis.nodes[0].ports[0].fields[0].path))
    .map(r=>r.node.nodeId));
  assert.ok(ids.length);
  console.log(ctx.graphId,references.length,'个有效引用，变更单位后定位',ids.join(','));
}
