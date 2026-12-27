// 服务发现按节点 ID 排序。首处修复应先于依赖它的节点，环路仍沿用服务端顺序。
export function firstProblem(rows,graph){
  const roots=rows.filter(row=>row.id===row.rootId&&row.target&&row.severity==='ERROR');
  const remaining=new Set(graph.nodes.map(node=>node.nodeId));
  while(remaining.size){
    const next=[...remaining].filter(id=>!graph.edges.some(e=>e.to.nodeId===id&&remaining.has(e.from.nodeId)));
    if(!next.length)break;
    const found=roots.find(row=>next.includes(row.target.nodeId));
    if(found)return found;
    for(const id of next)remaining.delete(id);
  }
  return roots[0];
}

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
    const edge=edges.get(issue.edgeId);
    const end=issue.nodeId&&edge?.from.nodeId===issue.nodeId?edge.from:edge?.to;
    const node=nodes.get(issue.nodeId??end?.nodeId);
    const focusInput=edge||issue.code==='FIELD_REFERENCE_INVALID'||issue.code==='TRUSTED_PROGRESS_REQUIRED';
    const target=node&&{...node,focusPort:focusInput?(issue.portId??end?.portId):null};
    return {
      id:ids.get(issue), rootId:ids.get(rootOf(issue)), code:issue.code, severity:issue.severity,
      message:[labels[issue.code], issue.portId, issue.fieldPath].filter(Boolean).join(' · '),
      target, action:target && '定位节点 · ' + titleOf(target)
    };
  });
}
