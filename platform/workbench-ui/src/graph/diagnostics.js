/** 仅沿服务标注的上游阻断边归组。来源缺失、有环或上游不止一项诊断时保留独立提示。 */
export function graphDiagnostics(issues, graph, labels, titleOf) {
  const nodes = new Map(graph.nodes.map(node => [node.nodeId, node]));
  const edges = new Map(graph.edges.map(edge => [edge.edgeId, edge]));
  const unique = new Map();
  for (const issue of issues) {
    if (issue.nodeId) unique.set(issue.nodeId, unique.has(issue.nodeId) ? null : issue);
  }
  const ids = new Map(issues.map((issue, index) => [issue, String(index)]));
  function rootOf(issue) {
    const seen = new Set();
    let current = issue;
    while (current.code === 'BLOCKED_BY_UPSTREAM') {
      const edge = edges.get(current.edgeId);
      if (!edge || edge.to.nodeId !== current.nodeId || seen.has(current)) return issue;
      seen.add(current);
      current = unique.get(edge.from.nodeId);
      if (!current) return issue;
    }
    return current;
  }
  return issues.map(issue => {
    const target = nodes.get(issue.nodeId);
    return {
      id:ids.get(issue), rootId:ids.get(rootOf(issue)), code:issue.code,
      message:[labels[issue.code], issue.portId, issue.fieldPath].filter(Boolean).join(' · '),
      target, action:target && '定位节点 · ' + titleOf(target)
    };
  });
}
