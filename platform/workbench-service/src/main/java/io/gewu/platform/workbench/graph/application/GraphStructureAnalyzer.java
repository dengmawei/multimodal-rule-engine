package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.Edge;
import java.util.*;

/** 只裁决拓扑。草稿保留无效边，只有已定位到唯一节点的边参与拓扑分析。 */
public final class GraphStructureAnalyzer {
  static final Comparator<Edge> EDGE_ORDER = Comparator.comparing(Edge::edgeId)
      .thenComparing(edge -> edge.from().nodeId()).thenComparing(edge -> edge.from().portId())
      .thenComparing(edge -> edge.to().nodeId()).thenComparing(edge -> edge.to().portId());
  public record Issue(String code, String nodeId, String edgeId, String portId) {}
  public record Result(List<String> order, List<Edge> edges, List<Issue> issues) {
    public Result {
      order = List.copyOf(order);
      edges = List.copyOf(edges);
      issues = List.copyOf(issues);
    }
  }

  public Result analyze(LogicalGraph graph) {
    var issues = new LinkedHashSet<Issue>();
    var nodeCounts = new TreeMap<String, Integer>();
    var edgeCounts = new TreeMap<String, Integer>();
    graph.nodes().forEach(node -> nodeCounts.merge(node.nodeId(), 1, Integer::sum));
    graph.edges().forEach(edge -> edgeCounts.merge(edge.edgeId(), 1, Integer::sum));

    var indegree = new HashMap<String, Integer>();
    nodeCounts.forEach((id, count) -> {
      if (count == 1) indegree.put(id, 0);
      else issues.add(new Issue("DUPLICATE_NODE_ID", id, null, null));
    });
    edgeCounts.forEach((id, count) -> {
      if (count > 1) issues.add(new Issue("DUPLICATE_EDGE_ID", null, id, null));
    });

    var connected = new ArrayList<Edge>();
    var outgoing = new HashMap<String, List<Edge>>();
    var incoming = new HashMap<String, List<Edge>>();
    for (var edge : graph.edges().stream().sorted(EDGE_ORDER).toList()) {
      boolean source = checkEndpoint(issues, nodeCounts, edge.edgeId(), edge.from(), "EDGE_SOURCE");
      boolean target = checkEndpoint(issues, nodeCounts, edge.edgeId(), edge.to(), "EDGE_TARGET");
      if (!source || !target || edgeCounts.get(edge.edgeId()) != 1) continue;
      connected.add(edge);
      outgoing.computeIfAbsent(edge.from().nodeId(), ignored -> new ArrayList<>()).add(edge);
      incoming.computeIfAbsent(edge.to().nodeId(), ignored -> new ArrayList<>()).add(edge);
      indegree.merge(edge.to().nodeId(), 1, Integer::sum);
    }

    // 同时可运行的节点按稳定 ID 排序，画布、连线和解析返回顺序不改变计划输入。
    var ready = new PriorityQueue<String>();
    indegree.forEach((node, count) -> { if (count == 0) ready.add(node); });
    var order = new ArrayList<String>();
    while (!ready.isEmpty()) {
      String node = ready.remove();
      order.add(node);
      indegree.remove(node);
      for (var edge : outgoing.getOrDefault(node, List.of()))
        if (indegree.merge(edge.to().nodeId(), -1, Integer::sum) == 0) ready.add(edge.to().nodeId());
    }
    describeCycles(new TreeSet<>(indegree.keySet()), outgoing, incoming, issues);
    return new Result(order, connected, List.copyOf(issues));
  }

  private static boolean checkEndpoint(Set<Issue> issues, Map<String, Integer> nodes, String edgeId,
      LogicalGraph.Endpoint endpoint, String prefix) {
    int count = nodes.getOrDefault(endpoint.nodeId(), 0);
    if (count == 1) return true;
    issues.add(new Issue(prefix + (count == 0 ? "_NOT_FOUND" : "_AMBIGUOUS"),
        endpoint.nodeId(), edgeId, endpoint.portId()));
    return false;
  }

  private static void describeCycles(Set<String> residual, Map<String, List<Edge>> outgoing,
      Map<String, List<Edge>> incoming, Set<Issue> issues) {
    if (residual.isEmpty()) return;
    var finished = finishOrder(residual, outgoing);
    var assigned = new HashSet<String>();
    // 剩余节点包含环和它的下游。反向强连通分量区分真正环与被阻塞节点。
    var blocked = new TreeSet<String>();
    while (!finished.isEmpty()) {
      String start = finished.removeLast();
      if (!assigned.add(start)) continue;
      var component = new HashSet<String>();
      var pending = new ArrayDeque<String>();
      pending.push(start);
      while (!pending.isEmpty()) {
        String node = pending.pop();
        component.add(node);
        for (var edge : incoming.getOrDefault(node, List.of())) {
          String prior = edge.from().nodeId();
          if (residual.contains(prior) && assigned.add(prior)) pending.push(prior);
        }
      }
      String first = Collections.min(component);
      var witness = incoming.getOrDefault(first, List.of()).stream()
          .filter(edge -> component.contains(edge.from().nodeId())).findFirst();
      if (witness.isPresent()) {
        var edge = witness.get();
        issues.add(new Issue("GRAPH_CYCLE", first, edge.edgeId(), edge.to().portId()));
      } else blocked.add(first);
    }
    blocked.forEach(node -> issues.add(new Issue("BLOCKED_BY_CYCLE", node, null, null)));
  }

  private record Frame(String node, Iterator<Edge> next) {}

  private static Deque<String> finishOrder(Set<String> residual, Map<String, List<Edge>> outgoing) {
    var finished = new ArrayDeque<String>();
    var seen = new HashSet<String>();
    var path = new ArrayDeque<Frame>();
    for (String start : residual) {
      if (!seen.add(start)) continue;
      path.push(new Frame(start, outgoing.getOrDefault(start, List.of()).iterator()));
      while (!path.isEmpty()) {
        var frame = path.peek();
        if (!frame.next().hasNext()) {
          finished.add(path.pop().node());
          continue;
        }
        String next = frame.next().next().to().nodeId();
        if (residual.contains(next) && seen.add(next))
          path.push(new Frame(next, outgoing.getOrDefault(next, List.of()).iterator()));
      }
    }
    return finished;
  }
}
