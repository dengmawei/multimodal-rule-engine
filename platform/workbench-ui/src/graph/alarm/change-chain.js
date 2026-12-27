import {portDecision, resolvedNode} from '../port-contract.js';

// 只建议替换服务端已定位的不兼容旁路。判断主路也可能继承残缺输入，
// 必须对同一修订的候选端口重新检查，不能按端口名称认定变化完整。
export function changeChainIssues(graph, analysis, available) {
  if (!analysis) return [];
  const issues = [];
  const node = id => graph.nodes.find(n => n.nodeId === id);
  for (const edge of graph.edges) {
    const route = node(edge.from.nodeId);
    const target = node(edge.to.nodeId);
    if (!target || route?.operatorType !== 'condition.route'
        || !['matched','unmatched','unknown'].includes(edge.from.portId)
        || !analysis.diagnostics.some(d => d.edgeId === edge.edgeId
          && d.code === 'INPUT_EVENT_INCOMPATIBLE' && d.severity === 'ERROR')) continue;

    const inputs = graph.edges.filter(e => e.to.nodeId === route.nodeId && e.to.portId === 'in');
    const from = inputs.length === 1 && inputs[0].from;
    const condition = from && node(from.nodeId);
    let edges = null;
    if (condition?.operatorType === 'condition.evaluate' && from.portId === 'out'
        && [route, condition, target].every(n => available(n) && resolvedNode(n,analysis))) {
      const without = {...graph, edges:graph.edges.filter(e => e !== edge)};
      if (portDecision(without,analysis,from,edge.to).match) {
        edges = graph.edges.map(e => e === edge ? {...edge, from:{...from}} : e);
      }
    }
    issues.push({edge, target, edges, from:edges && from});
  }
  return issues;
}
