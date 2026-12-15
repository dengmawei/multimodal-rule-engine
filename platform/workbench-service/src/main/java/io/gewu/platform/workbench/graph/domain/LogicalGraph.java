package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.Identity;
import java.util.*;

/** 稳定节点和边。布局、实时数据及 Planner 回执不属于业务图结构。 */
public record LogicalGraph(List<Node> nodes, List<Edge> edges) {
  public LogicalGraph {
    nodes = List.copyOf(nodes);
    edges = List.copyOf(edges);
  }

  public record Node(String nodeId, GraphPackageBinding packageBinding, String configJson) {
    public Node {
      new Identity(nodeId);
      Objects.requireNonNull(packageBinding);
      Objects.requireNonNull(configJson);
    }
  }

  public record Endpoint(String nodeId, String portId) {
    public Endpoint {
      new Identity(nodeId);
      new Identity(portId);
    }
  }

  public record Edge(String edgeId, Endpoint from, Endpoint to) {
    public Edge {
      new Identity(edgeId);
      Objects.requireNonNull(from);
      Objects.requireNonNull(to);
    }
  }
}
