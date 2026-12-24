import {exactFields,identity,revision} from '../preview/wire-values.js';
import {configForPage} from './configuration-wire.js';

const pointKey = p => JSON.stringify([identity(p.assetId),identity(p.businessPointId)]);
const portKey = p => JSON.stringify([identity(p.nodeId),identity(p.portId)]);

function requireEvidence(ok) {
  if (!ok) throw new Error('POINT_EVIDENCE_INCOMPLETE');
}

// 只使用已保存计划对应的角色与实际业务点。授权变动、迟到或旧版响应均不能填补本次缺口。
export async function frozenPointInputs(api,draft,fingerprint,signal) {
  const {graphId,revision:rev} = draft;
  revision(rev);
  const path = '/api/workbench/spaces/'+identity(api.space)+'/graphs/'+identity(graphId)+'/revisions/'+rev+'/point-inputs';
  const work = api.client.call(path,'GET',null,signal,{timeoutMillis:85000});
  return api.client.checked(work,value=>{
    exactFields(value,['spaceId','graphId','revision','planFingerprint','inputs']);
    requireEvidence(value.spaceId===api.space && value.graphId===graphId && value.revision===rev &&
      value.planFingerprint===fingerprint && /^sha256:[a-f0-9]{64}$/.test(fingerprint) &&
      Array.isArray(value.inputs) && value.inputs.length>0 && value.inputs.length<=10000);
    const seen = new Set();
    for (const input of value.inputs) {
      exactFields(input,['nodeId','portId','assetId','businessPointId']);
      const key = portKey(input)+identity(input.assetId);
      identity(input.businessPointId);
      requireEvidence(!seen.has(key));
      seen.add(key);
    }
    return value.inputs;
  });
}

// 由结果向上追溯到输入端口。同一采集节点的其他端口不自然构成依赖，跨组统计则保留全部成员。
function connectedInputs(graph,output,byPort) {
  const nodes = new Map(graph.nodes.map(node=>[node.nodeId,node]));
  const incoming = new Map();
  for (const edge of graph.edges) {
    if (!incoming.has(edge.to.nodeId)) incoming.set(edge.to.nodeId,[]);
    incoming.get(edge.to.nodeId).push(edge);
  }
  const seen = new Set(), inputs = [];
  const queue = [output];
  let grouped = false;
  while (queue.length) {
    const node = queue.pop();
    if (seen.has(node.nodeId)) continue;
    seen.add(node.nodeId);
    const edges = incoming.get(node.nodeId);
    requireEvidence(edges?.length);
    grouped ||= node.operatorType==='relation.group';
    for (const edge of edges) {
      const upstream = nodes.get(edge.from.nodeId);
      requireEvidence(upstream);
      if (upstream.operatorType!=='asset.input') {
        queue.push(upstream);
        continue;
      }
      const rows = byPort.get(portKey(edge.from));
      requireEvidence(rows?.length);
      inputs.push(...rows);
    }
  }
  requireEvidence(inputs.length>0);
  return {inputs,grouped};
}

// 目录声明影响类型，冻结快照限定可引用的真实点。逐输出比较，禁止把全图输入与输出做笛卡尔积。
export function verifyPointWrites(draft,inputs,plan) {
  requireEvidence(plan.graphId===draft.graphId && plan.graphRevision===draft.revision && plan.writes?.length);
  const byPort = new Map();
  for (const row of inputs) {
    const key = portKey(row);
    if (!byPort.has(key)) byPort.set(key,[]);
    byPort.get(key).push(row);
  }
  const outputs = new Map();
  for (const node of draft.graph.nodes) {
    if (node.operatorType!=='gewu.result.publish') continue;
    const config = configForPage(node.configJson);
    if (config.kind!=='POINT') continue;
    const {inputs:rows,grouped} = connectedInputs(draft.graph,node,byPort);
    const members = new Map();
    for (const row of rows) {
      const key = grouped ? '*' : row.assetId;
      if (!members.has(key)) members.set(key,new Set());
      members.get(key).add(pointKey(row));
    }
    outputs.set(node.nodeId,{config,members,grouped});
  }
  const covered = new Set();
  for (const write of plan.writes) {
    const output = outputs.get(write.nodeId);
    requireEvidence(output && write.bindingRevision===output.config.bindingRevision);
    const expected = output.members.get(output.grouped ? '*' : write.point.assetId);
    const actual = new Set(write.inputs.map(row=>pointKey(row.point)));
    requireEvidence(expected?.size && actual.size===expected.size && [...expected].every(key=>actual.has(key)));
    covered.add(write.nodeId);
  }
  requireEvidence(covered.size===outputs.size);
  return plan;
}
