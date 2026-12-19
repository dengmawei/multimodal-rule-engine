package io.gewu.platform.workbench.graph.temperature;

import static io.gewu.platform.workbench.graph.temperature.TemperaturePlan.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.Mode;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer;
import io.gewu.platform.workbench.graph.application.StagePlanner;
import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TemperaturePlanTest {
  @Test
  void compilesFourNodesAndFreezesTheGroupRouteAndState() throws Exception {
    var plan = fixed().compile();
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertEquals(plan, ExecutionPlanCodec.read(frozen));
    // 独立锁定已核对过的完整 v1，避免样例与比较器同时随默认参数漂移。
    assertEquals("sha256:77c5ae2690c5830b3bbce54c956c6dfe00d47f337e94c0ad585a87d343204688", frozen.digest().value());
    assertEquals(List.of("input", "associate", "mean", "output"),
        plan.nodes().stream().map(n -> n.resolved().nodeId().value()).toList());
    assertEquals(4, plan.stages().size());
    assertEquals(Map.of("by-group", Mode.KEY_BY, "complete", Mode.FORWARD, "publish", Mode.FORWARD),
        plan.exchanges().stream().collect(java.util.stream.Collectors.toMap(e -> e.edge().edgeId().value(),
            ExecutionPlan.ExchangeSpec::mode)));
    var associate = plan.nodes().get(1).resolved();
    assertEquals(List.of("groupId"), associate.requirements().partition().keySemantics().fields());
    assertEquals("latestByAsset", associate.stateDescriptors().get(0).stateName());
    assertEquals(ValueType.Primitive.STRING, associate.stateDescriptors().get(0).mapKeySchema());
    assertEquals(2, associate.stateDescriptors().get(0).resourceLimit().maximumEntries());
    assertEquals(Map.of(new Identity("G1"), fixed().snapshotRef().contentDigest()), associate.fixedDependencies());
    assertEquals(associate.fixedDependencies(), plan.nodes().get(0).resolved().fixedDependencies());

    var folder = Files.createDirectories(Path.of("target/group-temperature-plan"));
    Files.writeString(folder.resolve("fixed.json"), frozen.payload());
    Files.writeString(folder.resolve("fixed.digest"), frozen.digest().value());
  }

  @Test
  void plannerCannotInventMissingGroupStateSupport() throws Exception {
    var draft = fixed();
    var analysis = new GraphSemanticAnalyzer().analyze(draft.graph(), draft);
    var host = capabilities();
    var missingState = new StagePlanner.Capabilities(
        host.profile(), host.ordering(), host.time(), host.publication(), host.resourceClasses(), host.async(),
        Set.of(), host.changes(), host.exchange(), host.terminal(), host.connectorProfiles(), host.keyEncodings(),
        host.boundedEnd());
    var result = draft.plan(analysis, missingState);
    assertNull(result.plan());
    assertTrue(result.issues().stream().anyMatch(issue -> issue.code().equals("NODE_EXECUTION_PROFILE_UNSUPPORTED")
        && issue.nodeId().equals("associate")));
  }

  @Test
  void connectingASingleReadingToTheSetInputCannotProduceAPlan() throws Exception {
    var draft = fixed();
    var wrong = new LogicalGraph.Edge("wrong", new LogicalGraph.Endpoint("input", "reading"),
        new LogicalGraph.Endpoint("mean", "collection"));
    var graph = new LogicalGraph(draft.graph().nodes(), List.of(wrong, draft.edges().get(2)));
    var analysis = new GraphSemanticAnalyzer().analyze(graph, draft);
    assertTrue(analysis.issues().contains(new GraphSemanticAnalyzer.Issue(
        "INPUT_EVENT_INCOMPATIBLE", "mean", "wrong", "collection", "members", null)), analysis.issues()::toString);
    assertFalse(analysis.nodes().containsKey("mean"));
    assertNull(draft.plan(analysis, capabilities()).plan());
  }

  @ParameterizedTest
  @CsvSource({
      "15000,15001,associate", "EXCLUSIVE,INCLUSIVE,associate", "WAIT_FOR_ALL,SKIP_MISSING,associate",
      "EACH_NEW_SAMPLE,VALUE_CHANGE,associate", "EQUAL_PER_ASSET,PER_SAMPLE,mean",
      "EVERY_RESULT,ON_CHANGE,output", "properties.de,properties.nde,input", "℃,K,mean",
      "A,B,output"
  })
  void detectsBusinessDriftEvenForStructurallyValidPlans(String before, String after, String node) throws Exception {
    var draft = fixed();
    var config = draft.nodes().get(node).config();
    var edited = config.toString().replace(before, after);
    assertNotEquals(config.toString(), edited);
    var changed = draft.withConfig(node, edited).compile();
    assertTrue(differences(draft.compile(), changed).contains(node + ".config"));
  }

  @Test
  void comparesStoredPublicationWithItsIndependentDigest() throws Exception {
    var draft = fixed();
    var expected = draft.compile();
    var local = ExecutionPlanCodec.freeze(expected);
    var file = System.getProperty("temperature.publishedPlan");
    var digest = System.getProperty("temperature.publishedDigest");
    var evidence = System.getProperty("temperature.publishedHost");
    assertEquals(file == null, digest == null, "需同时提供发布计划及独立保存的正文摘要");
    assertEquals(file == null, evidence == null, "需同时提供宿主目录、授权及能力证据");
    var actual = file == null ? local : ExecutionPlanCodec.fromStored(
        new PackageDigest(digest), Files.readString(Path.of(file)));
    var plan = ExecutionPlanCodec.read(actual);
    assertEquals(List.of(), differences(expected, plan));
    var host = JSON.readValue(evidence == null ? resource("/group-temperature-plan/v1/host.json")
        : Files.readString(Path.of(evidence)), TemperatureAdmission.Host.class);
    var decision = TemperatureAdmission.decide(TemperatureAdmission.Phase.PUBLISH, draft, plan, host,
        resource("/point-contracts/v1/snapshot-1.json"));
    assertEquals("PUBLISHABLE", decision.code());
  }
}
