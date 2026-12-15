package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.workbench.graph.application.GraphStructureAnalyzer;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GraphStructureAnalyzerTest {
  private final GraphStructureAnalyzer analyzer = new GraphStructureAnalyzer();

  @Test void disconnectedDagComponentsAreOrderedByStableIdentityAndKeepExactEndpoints() {
    var aToZ = edge("second","a","out","z","left");
    var bToC = edge("first","b","out","c","right");
    var forward = graph(List.of("z","b","c","a"), aToZ,bToC);
    var reversed = graph(List.of("a","c","b","z"), bToC,aToZ);
    var result = analyzer.analyze(forward);
    assertEquals(List.of("a","b","c","z"),result.order());
    assertEquals(List.of(bToC,aToZ),result.edges());
    assertTrue(result.issues().isEmpty());
    assertEquals(result,analyzer.analyze(reversed));
  }

  @Test void danglingAndAmbiguousEdgesStayInTheInputAndAreNotReboundByName() {
    var graph = graph(List.of("a","x","x","z"),
        edge("missing","a","out","gone","in"),
        edge("ambiguous","x","out","z","in"),
        edge("same-edge-id","a","out","z","left"), edge("same-edge-id","a","out","z","right"));
    var result = analyzer.analyze(graph);
    assertEquals(List.of("a","z"),result.order());
    assertTrue(result.edges().isEmpty());
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("DUPLICATE_NODE_ID","x",null,null)));
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("EDGE_TARGET_NOT_FOUND","gone","missing","in")));
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("EDGE_SOURCE_AMBIGUOUS","x","ambiguous","out")));
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("DUPLICATE_EDGE_ID",null,"same-edge-id",null)));
    assertEquals(4,graph.edges().size());
  }

  @Test void reportsCycleEdgesAndBlockedDescendantsWithoutBlockingIndependentBranches() {
    var independent = edge("healthy","in","out","out","in");
    var graph = graph(List.of("out","tail","b","a","in","self"),
        edge("ab","a","out","b","in"),edge("ba","b","out","a","in"),
        edge("bc","b","out","tail","in"),edge("self-loop","self","out","self","in"),independent);
    var result = analyzer.analyze(graph);
    assertEquals(List.of("in","out"),result.order());
    assertTrue(result.edges().contains(independent));
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("GRAPH_CYCLE","a","ba","in")));
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("GRAPH_CYCLE","self","self-loop","in")));
    assertTrue(result.issues().contains(new GraphStructureAnalyzer.Issue("BLOCKED_BY_CYCLE","tail",null,null)));
    assertFalse(result.issues().stream().anyMatch(i -> i.code().equals("GRAPH_CYCLE") && "bc".equals(i.edgeId())));
  }

  @Test void retainsEndpointDiagnosticsEvenWhenTheEdgeIdentityIsRepeated() {
    var unresolvedA = edge("repeat","a","out","missing-a","left");
    var unresolvedB = edge("repeat","a","out","missing-b","right");
    var result = analyzer.analyze(graph(List.of("a"),unresolvedB,unresolvedA));
    assertEquals(List.of(
        new GraphStructureAnalyzer.Issue("DUPLICATE_EDGE_ID",null,"repeat",null),
        new GraphStructureAnalyzer.Issue("EDGE_TARGET_NOT_FOUND","missing-a","repeat","left"),
        new GraphStructureAnalyzer.Issue("EDGE_TARGET_NOT_FOUND","missing-b","repeat","right")
    ),result.issues());
    assertTrue(result.edges().isEmpty());
    assertEquals(result,analyzer.analyze(graph(List.of("a"),unresolvedA,unresolvedB)));
  }

  @Test void retainsADeepUnresolvedGraphWithoutUsingTheJvmStack() {
    int count = 4_000;
    var nodes = new ArrayList<String>();
    var edges = new ArrayList<LogicalGraph.Edge>();
    for(int n=0;n<count;n++) {
      nodes.add("n"+n);
      if(n>0) edges.add(edge("e"+n,"n"+(n-1),"out","n"+n,"in"));
    }
    edges.add(edge("cycle","n"+(count-1),"out","n0","in"));
    var result = analyzer.analyze(graph(nodes,edges.toArray(LogicalGraph.Edge[]::new)));
    assertTrue(result.order().isEmpty());
    assertEquals(1,result.issues().stream().filter(i -> i.code().equals("GRAPH_CYCLE")).count());
    assertTrue(result.issues().stream().noneMatch(i -> i.code().equals("BLOCKED_BY_CYCLE")));
  }

  private static LogicalGraph graph(List<String> ids, LogicalGraph.Edge... edges) {
    var binding = new GraphPackageBinding(PackageDigest.ofBytes(new byte[]{1}).value(),"test.rule.node",1);
    return new LogicalGraph(ids.stream().map(id -> new LogicalGraph.Node(id,binding,"{}")).toList(),List.of(edges));
  }

  private static LogicalGraph.Edge edge(String id,String source,String out,String target,String in) {
    return new LogicalGraph.Edge(id,new LogicalGraph.Endpoint(source,out),new LogicalGraph.Endpoint(target,in));
  }
}
