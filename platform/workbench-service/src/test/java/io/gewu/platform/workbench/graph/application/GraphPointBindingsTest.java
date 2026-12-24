package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.examples.temperature.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer.*;
import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GraphPointBindingsTest {
  private final Identity space = new Identity("plant-a");
  private final Identity group = new Identity("G1");
  private final Context base = new Context(new Revision("1"), Map.of());

  private AssetBindingSnapshot snapshot() throws IOException {
    try (var file = getClass().getResourceAsStream("/point-contracts/v1/snapshot-1.json")) {
      var ref = new SnapshotRef(space, group, new Revision("1"),
          new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
      return new AssetBindingSnapshotJsonCodec().read(new String(file.readAllBytes(), StandardCharsets.UTF_8),
          ref, new ReadScope(space, Set.of(group)));
    }
  }

  private LogicalGraph graph(String ref) {
    String digest = "sha256:" + "a".repeat(64);
    var input = new LogicalGraph.Node("input", new GraphPackageBinding(digest, "gewu.point.input", 2), """
        {"sourceInstanceId":"topic-instance-7","streamId":"pump-temperature","streamRevision":"1",
         "parserRevision":"3","templatePointId":"pump.driveTemperature","fieldPath":"properties.de","snapshot":%s}
        """.formatted(ref));
    var associate = new LogicalGraph.Node("associate", new GraphPackageBinding(digest, "gewu.member.association", 2),
        "{\"groupId\":\"G1\",\"members\":[\"P101\",\"P102\"],\"snapshot\":" + ref + "}");
    var mean = new LogicalGraph.Node("mean", new GraphPackageBinding(digest, "gewu.set.mean", 2), "{}");
    return new LogicalGraph(List.of(input, associate, mean), List.of(new LogicalGraph.Edge("a",
        new LogicalGraph.Endpoint("input","reading"), new LogicalGraph.Endpoint("associate","sample"))));
  }

  private GraphPointBindings.Result prepare(GraphPointBindings.Reader reader, String ref) throws InterruptedException {
    return new GraphPointBindings(reader).prepare("current", space, graph(ref), base,
        System.nanoTime() + Duration.ofSeconds(5).toNanos());
  }

  private String reference() throws IOException {
    return GraphDocuments.read(new AssetBindingSnapshotJsonCodec().write(snapshot())).path("ref").toString();
  }

  @Test void validityIsCheckedBeforePackageSchemaAndTargetGrantsAreExplicit() throws Exception {
    var snapshot = snapshot();
    var nodes = graph(reference()).nodes();
    var original = nodes.get(1);
    var output = new LogicalGraph.Node("out",
        new GraphPackageBinding(original.packageBinding().digest(), "gewu.result.output", 2),
        "{\"targets\":[{\"id\":\"A\",\"bindingRevision\":\"7\"}]}");
    for (int millis : List.of(0, 15000, 90000)) {
      var associate = new LogicalGraph.Node("associate", original.packageBinding(),
          new ConfigurationJsonCodec().canonicalize(original.configJson().replaceFirst(
              "\\{", "{\"validForMillis\":" + millis + ",")).json());
      var input = new LogicalGraph(List.of(associate, output), List.of());
      var result = new GraphPointBindings((token, ref, budget) -> snapshot)
          .prepare("user", space, input, base, System.nanoTime() + 1_000_000_000);
      if (millis == 15000) assertFalse(result.failures().containsKey("associate"));
      else {
        var issue = result.failures().get("associate");
        assertNotNull(issue);
        assertEquals(millis == 0 ? "VALIDITY_INVALID" : "VALIDITY_SCOPE_DENIED", issue.code());
        assertEquals("validForMillis", issue.fieldPath());
      }
      assertTrue(result.failures().containsKey("out"));
      assertEquals("TARGET_SCOPE_DENIED", result.failures().get("out").code());
    }
  }

  @Test void outputDirectoryIsScopedAndRecheckedForEveryPreview() throws Exception {
    var row = """
        {"spaceId":"plant-a","objectId":"P101","id":"delivery","bindingRevision":"7",
         "kind":"HTTP","fields":{"dp":{"type":"DECIMAL:8:2","unit":"MPa"}}}
        """;
    var nodes = graph(reference()).nodes();
    for (var kind : List.of("HTTP", "POINT")) {
      var output = new LogicalGraph.Node("out",
          new GraphPackageBinding(nodes.get(0).packageBinding().digest(), "gewu.result.publish", 2),
          """
          {"target":"delivery","bindingRevision":"7","kind":"%s"}
          """.formatted(kind));
      var input = new LogicalGraph(List.of(output, nodes.get(2)), List.of());
      var target = row.replace("HTTP", kind);
      var directory = new java.util.concurrent.atomic.AtomicReference<>("[" + target + "]");
      var bindings = new GraphPointBindings((token, ref, budget) -> fail(), () -> "", directory::get);
      assertTrue(bindings.directory(new Identity("plant-b")).isEmpty());
      var result = bindings.prepare("user", space, input, base, System.nanoTime() + 1_000_000_000);
      assertTrue(result.contexts().get(new Identity("mean")).resources().isEmpty());
      var resource = result.contexts().get(new Identity("out")).resources().get(new Identity("delivery"));
      assertEquals(Set.of(kind.equals("HTTP") ? "result.publish" : "point.write"), resource.permittedActions());
      assertEquals(new PublicValue.TextValue("P101"), resource.description().values().get("objectId"));

      for (var denied : List.of(target.replace("plant-a", "plant-b"), target.replace("7", "8"),
          target.replace(kind, kind.equals("HTTP") ? "POINT" : "HTTP"), "")) {
        directory.set("[" + denied + "]");
        var failed = bindings.prepare("user", space, input, base, System.nanoTime() + 1_000_000_000);
        assertEquals("TARGET_SCOPE_DENIED", failed.failures().get("out").code());
      }
      for (var invalid : List.of(target + "," + target, target.replace("\"unit\"", "\"token\""))) {
        directory.set("[" + invalid + "]");
        assertThrows(io.gewu.platform.workbench.graph.domain.GraphException.class, () -> bindings.directory(space));
      }
    }
  }

  @Test void directoryEndpointChecksAuthorityBeforeReadingAndNeverCachesTargets() throws Exception {
    var bearer = "Bearer " + "A".repeat(40);
    var authority = org.mockito.Mockito.mock(GraphSaveCoordinator.class);
    org.mockito.Mockito.when(authority.authorize(bearer, "plant-b", false))
        .thenThrow(new GraphException("FORBIDDEN", 403));
    var reads = new AtomicInteger();
    var points = new GraphPointBindings((token, ref, budget) -> fail(), () -> "", () -> {
      reads.incrementAndGet();
      return """
          [{"spaceId":"plant-a","objectId":"P001","id":"receipt","kind":"HTTP","bindingRevision":"9",
            "fields":{"dp":{"type":"DECIMAL:8:2","unit":"MPa"}}},
           {"spaceId":"plant-b","objectId":"P002","id":"private","kind":"POINT","bindingRevision":"7",
            "fields":{"value":{"type":"FLOAT64"}}}]
          """;
    });
    var service = new GraphWorkbenchService(null, null, authority, null, null, null, null,
        Duration.ofSeconds(5), points, null);
    var controller = new io.gewu.platform.workbench.graph.api.GraphWorkbenchController(service, null, null, java.util.Optional.empty());
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
    var path = "/api/workbench/spaces/{space}/output-targets";
    assertEquals(401, mvc.perform(get(path, "plant-a")).andReturn().getResponse().getStatus());
    assertEquals(403, mvc.perform(get(path, "plant-b").header("Authorization", bearer))
        .andReturn().getResponse().getStatus());
    assertEquals(0, reads.get());

    var response = mvc.perform(get(path, "plant-a").header("Authorization", bearer)).andReturn().getResponse();
    org.mockito.Mockito.verify(authority).authorize(bearer, "plant-a", false);
    assertEquals(200, response.getStatus());
    assertEquals("no-store", response.getHeader("Cache-Control"));
    var rows = GraphDocuments.read(response.getContentAsString());
    assertEquals(1, rows.size());
    assertEquals("receipt", rows.get(0).path("id").asString());
    assertEquals("DECIMAL:8:2", rows.get(0).path("fields").path("dp").path("type").asString());
  }

  @Test void canvasMappingResolvesWithTheActualOutputPackage() {
    var targets = OutputTargets.read("""
        [{"spaceId":"plant-a","objectId":"P001","id":"receipt","kind":"HTTP","bindingRevision":"9",
          "fields":{"dp":{"type":"DECIMAL:8:2","unit":"MPa"}}}]
        """, space);
    var json = """
        {"sourceNode":"pair","sourcePort":"difference","structure":"ROW","ruleVersion":"v1",
         "kind":"HTTP","target":"receipt","bindingRevision":"9","publish":"ON_CHANGE","compare":["dp"],
         "fields":[{"source":"delta","name":"dp","spec":{"type":"DECIMAL:8:2","unit":"MPa"}}]}
        """;
    var snapshot = OutputTargets.resolve(targets, GraphDocuments.read(json));
    var config = new ConfigurationJsonCodec().canonicalize(json);
    var context = new ResolveContext(new Identity("publish"), base.revision(),
        Map.of(snapshot.resourceId(), snapshot), Set.of("PORT_DISCOVERY_V1"), new ResolveContext.Binding(
            PackageDigest.ofBytes(new byte[]{1}), OutputTargets.OPERATOR, config.fingerprint()));
    var contract = new EventContract(new Identity("pressure"), Set.of("ROW"), Map.of("delta",
        new EventContract.Field(new ValueType.DecimalType(8, 2), true, "MPa", null)),
        new EventContract.KeySemantics("pump", List.of("entityKey"), new Identity("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false),
        Set.of("ORIGINAL_VALID"));
    var edge = new InputContracts.Binding(new Identity("edge"), new Identity("pair"), "difference", contract);
    var planner = new io.gewu.examples.output.ResultOutput();
    var inputs = new InputContracts(Map.of("result", List.of(edge)));
    var output = planner.resolve(context, new ConfigView(config.value()), inputs);
    assertEquals(Map.of(snapshot.resourceId(), snapshot.contentDigest()), output.fixedDependencies());

    // 即使绕过面板直接提交改写过的配置，也不得覆盖目标声明。
    var changed = new ConfigurationJsonCodec().canonicalize(json.replace("MPa", "kPa"));
    assertEquals("OUTPUT_TARGET_FIELDS", assertThrows(IllegalArgumentException.class,
        () -> planner.resolve(context, new ConfigView(changed.value()), inputs)).getMessage());
  }

  @Test void exactOutputFieldTypesArePreserved() {
    var decimal = new ValueType.DecimalType(8, 2);
    assertEquals("DECIMAL:8:2", GraphWorkbenchService.outputSpec(decimal).type());
    var members = new ValueType.ArrayType(
        new ValueType.ObjectType(Map.of("delta",
            new ValueType.FieldSpec(decimal, true))));
    assertEquals(List.of(new GraphWorkbenchService.MemberColumn("delta", "DECIMAL:8:2")),
        GraphWorkbenchService.outputSpec(members).columns());
  }

  @Test void targetGrantBindsSpaceRevisionAndNode() throws Exception {
    var nodes = graph(reference()).nodes();
    var output = new LogicalGraph.Node("out",
        new GraphPackageBinding(nodes.get(0).packageBinding().digest(), "gewu.result.output", 2),
        "{\"targets\":[{\"id\":\"A\",\"bindingRevision\":\"7\"}]}");
    var input = new LogicalGraph(List.of(output, nodes.get(2)), List.of());
    for (var grant : List.of("plant-a/A/7", "plant-b/A/7", "plant-a/A/8")) {
      var result = new GraphPointBindings((token, ref, budget) -> fail(), () -> grant)
          .prepare("user", space, input, base, System.nanoTime() + 1_000_000_000);
      assertTrue(result.contexts().get(new Identity("mean")).resources().isEmpty());
      if (grant.equals("plant-a/A/7")) {
        var target = result.contexts().get(new Identity("out")).resources().get(new Identity("A"));
        assertEquals(Set.of("result.publish"), target.permittedActions());
        assertEquals(new PublicValue.TextValue("7"), target.description().values().get("bindingRevision"));
      } else assertEquals("TARGET_SCOPE_DENIED", result.failures().get("out").code());
    }
  }

  /** 使用四个正式 Planner。发现阶段以样例回执替代包服务，不把它作为真实上架或持有证明。 */
  @Test void approvedProfileCompilesFourOperatorsAndFreezesAuthorizedTarget() throws Exception {
    var json = Files.readString(Path.of("../config-examples/graph-temperature-profile.json.example"));
    var settings = GraphDocuments.decode(json, GraphPlanningProfile.Settings.class);
    var profile = new GraphPlanningProfile(settings);
    var ids = List.of("input", "associate", "mean", "output");
    var types = List.of("gewu.point.input", "gewu.member.association", "gewu.set.mean", "gewu.result.output");
    List<OperatorPlanner> planners = List.of(new PointSource.Planner(), new MemberAssociation.Planner(),
        new SetMean.Planner(), new ResultSink.Planner());
    var nodes = new ArrayList<LogicalGraph.Node>();
    for (int i = 0; i < ids.size(); i++) {
      var binding = settings.bindings().get(i);
      nodes.add(new LogicalGraph.Node(ids.get(i), new GraphPackageBinding(binding.packageDigest(), types.get(i), 2),
          new ConfigurationJsonCodec().canonicalize(binding.configJson()).json()));
    }
    var graph = new LogicalGraph(nodes, List.of(
        edge("input", "reading", "associate", "sample"),
        edge("associate", "members", "mean", "collection"),
        edge("mean", "average", "output", "result")));
    var prepared = new GraphPointBindings((token, ref, budget) -> snapshot(), () -> "plant-a/A/7")
        .prepare("user", space, graph, profile.context(space), System.nanoTime() + 1_000_000_000);
    assertTrue(prepared.failures().isEmpty(), prepared.failures().toString());

    var analysis = new GraphSemanticAnalyzer().analyze(graph, new NodePlanner() {
      private ResolvedNode resolveNode(LogicalGraph.Node node, InputContracts inputs) {
        var config = new ConfigurationJsonCodec().canonicalize(node.configJson());
        var id = new Identity(node.nodeId());
        var ctx = prepared.contexts().get(id);
        var binding = node.packageBinding();
        var context = new ResolveContext(id, ctx.revision(), ctx.resources(), Set.of("KEYED_STATE_V1"),
            new ResolveContext.Binding(new PackageDigest(binding.digest()), binding.operatorType(), config.fingerprint()));
        return planners.get(ids.indexOf(node.nodeId())).resolve(context, new ConfigView(config.value()), inputs);
      }

      public Reply<Discovery> discover(LogicalGraph.Node node) {
        var resolved = resolveNode(node, new InputContracts(Map.of()));
        var config = new ConfigurationJsonCodec().canonicalize(node.configJson());
        var context = prepared.contexts().get(resolved.nodeId());
        return new Reply<>("OK", new Discovery(node.nodeId(), node.packageBinding(), new Identity("approved"),
            config.json(), config.fingerprint(), resolved.portShape(),
            PlanningFingerprint.of("node-resource-context-v1", context)), List.of());
      }

      public Reply<Resolution> resolve(Discovery proof, InputContracts inputs) {
        var node = nodes.get(ids.indexOf(proof.nodeId()));
        return new Reply<>("OK", new Resolution(proof.binding(), proof.validationAttempt(), resolveNode(node, inputs)),
            List.of());
      }
    }, prepared.failures());
    var planned = new StagePlanner().plan(analysis, profile.approved(space, analysis), List.of(), profile.capabilities());
    assertNotNull(planned.plan(), planned.issues().toString());

    var encoded = ExecutionPlanCodec.freeze(planned.plan());
    Files.writeString(Path.of("target/temperature-admission.json"), encoded.payload());
    var frozen = ExecutionPlanCodec.read(encoded);
    assertEquals(planned.plan(), frozen);
    assertEquals(3, frozen.exchanges().size());
    assertEquals(List.of("P101", "P102"), PointAdmission.scope(frozen, "plant-a").members());
    var inputs = GraphExplanation.inputs(frozen, prepared.contexts());
    assertEquals(1, inputs.size());
    assertEquals("G1", inputs.get(0).groupId());
    assertEquals(2, inputs.get(0).denominator());
    assertEquals(List.of("P101", "P102"), inputs.get(0).bindings().stream()
        .map(GraphWorkbenchService.PointInput::assetId).toList());
    var sink = frozen.nodes().stream().filter(node -> "output".equals(node.resolved().nodeId().value()))
        .findFirst().orElseThrow().resolved();
    assertEquals(Set.of(new Identity("A")), sink.fixedDependencies().keySet());
  }

  private LogicalGraph.Edge edge(String from, String output, String to, String input) {
    return new LogicalGraph.Edge(from + "-" + to, new LogicalGraph.Endpoint(from, output),
        new LogicalGraph.Endpoint(to, input));
  }

  @Test void shareOnlyWithinRequestAndLimitEachGrant() throws Exception {
    var count = new AtomicInteger();
    var snapshot = snapshot();
    GraphPointBindings.Reader reader = (token, ref, remaining) -> {
      assertEquals("current", token);
      assertEquals(snapshot.ref(), ref);
      count.incrementAndGet();
      return snapshot;
    };
    var result = prepare(reader, reference());
    assertTrue(result.failures().isEmpty());
    var contexts = result.contexts();
    assertEquals(Set.of("group.read","stream.read"),
        contexts.get(new Identity("input")).resources().get(group).permittedActions());
    assertEquals(Set.of("group.read"), contexts.get(new Identity("associate")).resources().get(group).permittedActions());
    assertTrue(contexts.get(new Identity("mean")).resources().isEmpty());
    assertEquals(1, count.get());
    prepare(reader, reference());
    assertEquals(2, count.get());
  }

  @Test void missingDeniedMismatchAndUnavailableStayDistinct() throws Exception {
    GraphPointBindings.Reader forbidden = (token, ref, remaining) -> fail("must not read");
    var missing = prepare(forbidden, "null").failures().get("input");
    assertEquals("BINDING_MISSING", missing.code());
    assertEquals("reading", missing.portId());
    assertEquals("properties.de", missing.fieldPath());
    assertEquals(2, prepare(forbidden, reference().replace("plant-a", "other")).failures().size());
    assertEquals(2, prepare((token, ref, remaining) -> null, reference()).failures().size());
    assertEquals(2, prepare((token, ref, remaining) -> snapshot(),
        reference().replace("\"1\"", "\"2\"")).failures().size());
    var offline = prepare((token, ref, remaining) -> { throw new IOException(); }, reference());
    assertEquals("NODE_RESOLUTION_UNAVAILABLE", offline.failures().get("input").code());
  }
}
