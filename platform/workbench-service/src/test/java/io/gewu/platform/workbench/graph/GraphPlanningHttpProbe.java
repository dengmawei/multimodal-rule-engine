package io.gewu.platform.workbench.graph;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer;
import io.gewu.platform.workbench.graph.application.GraphRunPreparation;
import io.gewu.platform.workbench.graph.application.PackageGraphClient;
import io.gewu.platform.workbench.graph.application.StagePlanner;
import io.gewu.platform.workbench.graph.application.StagePlanner.*;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.config.GraphWorkbenchConfiguration;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import static org.junit.jupiter.api.Assertions.*;

/** 跨制品验收使用实际工作台客户端和分析器，尚未发布浏览器图入口。 */
public final class GraphPlanningHttpProbe {
  private GraphPlanningHttpProbe() {}

  public static Map<String,Object> run(String graphConfig, String proxy, String bearer, String space,
      String digest, String operatorType, long generation) throws InterruptedException {
    try (var context = new AnnotationConfigApplicationContext()) {
      context.getEnvironment().setActiveProfiles("t02-isolated-test");
      context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("graph-planning-acceptance",
          Map.of("gewu.graph-saves.enabled","true","gewu.graph-saves.runtime-file",graphConfig,
              "gewu.t02.proxy-file",proxy,"gewu.graph-planning.enabled","true")));
      context.register(GraphWorkbenchConfiguration.class);
      context.refresh();
      var http = context.getBean(HttpPackagePlanningClient.class);
      var binding = new GraphPackageBinding(digest,operatorType,generation);
      var graph = new LogicalGraph(List.of(new LogicalGraph.Node("sink", binding, "{\"role\":\"sink\"}"),
          new LogicalGraph.Node("source", binding, "{\"role\":\"source\"}"),
          new LogicalGraph.Node("clean-b",binding,"{\"role\":\"operator\"}"),
          new LogicalGraph.Node("clean-a",binding,"{\"role\":\"operator\"}")),
          List.of(edge("source","clean-a"),edge("clean-a","clean-b"),edge("clean-b","sink")));
      var resourceId = new Identity("units");
      var resource = new ResourceSnapshot(resourceId,ResourceSnapshot.Kind.UNIT_DICTIONARY,
          PackageDigest.ofBytes(new byte[]{1}),
          new PublicValue.ObjectValue(Map.of("temperature",new PublicValue.TextValue("℃"))),Set.of("read","describe"));
      var frozen = new Context(new Revision("1"), Map.of(resourceId,resource));
      var resources = new HashMap<Identity,Context>();
      for (var node : graph.nodes()) resources.put(new Identity(node.nodeId()),frozen);
      var result = context.getBean(GraphSemanticAnalyzer.class).analyze(graph,
          http.bind(bearer,new Identity(space),resources));
      assertTrue(result.issues().isEmpty(), () -> result.issues().stream().map(GraphSemanticAnalyzer.Issue::code).toList().toString());
      assertEquals(List.of("source","clean-a","clean-b","sink"), List.copyOf(result.nodes().keySet()));
      assertEquals("temperature", result.edgeContracts().get("link-sink").contractId().value());
      var attempt = result.discovered().get("sink").validationAttempt().value();
      assertEquals(attempt, result.discovered().get("source").validationAttempt().value());
      var profile = new Identity("fixture-connector");
      var connector = new Connector(profile,resource.contentDigest());
      var operators = new NodeEvidence(Role.OPERATOR,null,true,false,Set.of("out"),false);
      var caps = new Capabilities(new Identity("sample-v1"),Set.of(new Identity("ordered")),Set.of(new Identity("event-time")),
          Set.of(new Identity("append")),Set.of(new Identity("default")),Set.of(NodeRequirements.AsyncMode.NONE),Set.of(),
          Set.of(EventContract.ChangeMode.APPEND),Map.of(Mode.FORWARD,Set.of(new Identity("ordered"))),
          Set.of(),Set.of(profile),Set.of(),false);
      var preview = context.getBean(StagePlanner.class).plan(result,Map.of(
          "source",new NodeEvidence(Role.SOURCE,connector,false,false,Set.of("out"),true),
          "clean-a",operators,"clean-b",operators,
          "sink",new NodeEvidence(Role.SINK,connector,false,false,Set.of(),false)),List.of(),caps);
      assertTrue(preview.issues().isEmpty(), preview.issues().toString());
      var plan = preview.plan();
      assertEquals(3,plan.stages().size());
      assertEquals(List.of(new Identity("clean-a"),new Identity("clean-b")),plan.stages().get(1).nodeIds());
      assertEquals(new Identity("link-clean-b"),plan.stages().get(1).internalEdges().get(0).edgeId());
      assertEquals(Set.of("link-clean-a","link-sink"),
          Set.copyOf(plan.exchanges().stream().map(edge -> edge.edge().edgeId().value()).toList()));
      return Map.of("resolvedNodes",result.nodes().keySet(),"propagatedEdge","link-sink",
          "contract","temperature","attempt",attempt,"catalogGeneration",generation,"planFingerprint",plan.planFingerprint().value(),
          "stages",plan.stages().stream().map(stage -> stage.nodeIds().stream().map(Identity::value).toList()).toList(),
          "exchanges",plan.exchanges().stream().map(exchange -> exchange.edge().edgeId().value()).toList());
    }
  }

  private static LogicalGraph.Edge edge(String from,String to) {
    return new LogicalGraph.Edge("link-" + to,new LogicalGraph.Endpoint(from,"out"),new LogicalGraph.Endpoint(to,"in"));
  }

  public static Map<String,Object> checkFrozen(String graphConfig,String proxy,String bearer,String space,String digest,
      String graph,String fingerprint,String sinkProfile,boolean stale) {
    try(var context=new AnnotationConfigApplicationContext()) {
      context.getEnvironment().setActiveProfiles("t02-isolated-test");
      context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("stored-graph-acceptance",
          Map.of("gewu.graph-saves.enabled","true","gewu.graph-saves.runtime-file",graphConfig,"gewu.t02.proxy-file",proxy)));
      context.register(GraphWorkbenchConfiguration.class);
      context.refresh();
      var actor=context.getBean(PackageGraphClient.class).authorize(bearer,space);
      var preparation=context.getBean(GraphRunPreparation.class);
      var packageDigest=new PackageDigest(digest);
      var planDigest=new PackageDigest(fingerprint);
      var ordering=Boolean.getBoolean("wp05.state") ? Set.of(new Identity("ordered"),new Identity("unordered"))
          : Set.of(new Identity("ordered"));
      var profile=new SamplePlanAdmission.Profile(Set.of(new Connector(new Identity("sample-in"),packageDigest)),
          Set.of(new Connector(new Identity(sinkProfile),packageDigest)),Set.of(new Identity("event-time")),
          ordering,Set.of(new Identity("append")),Set.of(new Identity("default")));
      var revision=new Revision("1");
      if(stale) {
        assertEquals("GRAPH_REVISION_CONFLICT",assertThrows(GraphException.class,
            () -> preparation.sample(actor,graph,revision,planDigest,profile)).code());
        assertEquals("GRAPH_PLAN_NOT_VALID",assertThrows(GraphException.class,
            () -> preparation.sample(actor,graph,new Revision("3"),planDigest,profile)).code());
        return Map.of("staleRevisionRejected",true,"invalidCurrentRejected",true);
      }
      var prepared=preparation.sample(actor,graph,revision,planDigest,profile);
      assertEquals(3,prepared.plan().stages().size());
      assertEquals(2,prepared.plan().exchanges().size());
      var proof=prepared.graphReferences().get(0);
      assertEquals(1,prepared.graphReferences().size());
      assertEquals(packageDigest.value(),proof.digest());
      assertEquals(prepared.plan().nodes().get(0).validationAttempt().value(),proof.validationAttemptId());
      var wrongTarget=new SamplePlanAdmission.Profile(profile.finiteSources(),
          Set.of(new Connector(new Identity(sinkProfile),PackageDigest.ofBytes(new byte[]{1}))),
          profile.timeProfiles(),profile.orderingProfiles(),profile.publicationProfiles(),profile.resourceClasses());
      assertEquals("SAMPLE_CAPTURE_NOT_ADMITTED",assertThrows(GraphException.class,
          () ->preparation.sample(actor,graph,revision,planDigest,wrongTarget)).code());
      assertEquals("GRAPH_PLAN_CHANGED",assertThrows(GraphException.class,
          () ->preparation.sample(actor,graph,revision,packageDigest,profile)).code());
      return Map.of("planFingerprint",prepared.plan().planFingerprint().value(),"revision",prepared.revision().value(),
          "realGraphReference",proof.referenceId(),"validationAttempt",proof.validationAttemptId(),
          "stages",prepared.plan().stages().size(),"unapprovedCaptureRejected",true);
    }
  }
}
