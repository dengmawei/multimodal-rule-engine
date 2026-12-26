package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.examples.fields.*;
import io.gewu.examples.members.*;
import io.gewu.examples.output.ResultOutput;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.*;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import java.time.Duration;
import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** 使用实际 SDK 算子。包安装回执、资产库与目录是离线替身，不签发运行授权。 */
class SamplingCompilationTest {
  private static final Identity SPACE = id("plant");
  private static final Revision REV = new Revision("1");
  private static final String SPEC = """
      {"type":"FLOAT64","unit":"MPa"}
      """.strip();
  private static final ConfigurationJsonCodec CONFIG = new ConfigurationJsonCodec();
  private final Map<String, OperatorPlanner> packages = Map.of(
      "asset.input", new DataInput(), "asset.associate", new SameAsset(),
      "field.arithmetic", new Calculation(), "relation.group", new RelationGroup(),
      "collection.statistics", new SetStatistics(), "gewu.result.publish", new ResultOutput());
  private final List<Node> nodes = new ArrayList<>();
  private final List<Edge> edges = new ArrayList<>();
  private final List<String> targets = new ArrayList<>();
  private Identity space = SPACE;
  private MultiRoleSnapshot snapshot = snapshot(space);
  private String draftJson;

  private static Identity id(String value) { return new Identity(value); }

  private static MultiRoleSnapshot snapshot(Identity space) {
    var stream = new StreamRef(space, id("sensors"), id("pumps"), REV, REV);
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, TemplatePoint>();
    var bindings = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
    for (var role : List.of("inlet", "outlet")) {
      fields.add(new PointField("properties." + role, id(role), ValueType.Primitive.FLOAT64, "MPa"));
      templates.put(id(role), new TemplatePoint(id("pump." + role), id(role), ValueType.Primitive.FLOAT64, "MPa"));
      bindings.put(id(role), new MultiRoleSnapshot.RoleBinding(stream,
          new Binding(id("raw." + role), id("device"), "properties." + role, id("P101." + role), REV)));
    }
    var content = new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, stream, fields)), templates,
        Map.of(), Map.of(id("P101"), new MultiRoleSnapshot.Member(id("pump"), Map.of())),
        Map.of(id("P101"), bindings));
    return new AssetBindingSnapshotJsonCodec().freezeRoles(space, id("G1"), REV, content);
  }

  private static JsonNode examples(String module) throws IOException {
    try (var in = SamplingCompilationTest.class.getResourceAsStream("/" + module + "/package/examples.json")) {
      return GraphDocuments.read(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private void node(String name, String type, String config) {
    var digest = PackageDigest.ofBytes(type.getBytes(StandardCharsets.UTF_8));
    nodes.add(new Node(name, new GraphPackageBinding(digest.value(), type, 1), config));
  }

  private void edge(String from, String port, String to, String input) {
    edges.add(new Edge(to + "." + input, new Endpoint(from, port), new Endpoint(to, input)));
  }

  private void sink(String name, String from, String source, String kind) {
    targets.add("""
        {"spaceId":"plant","objectId":"P101","id":"%s","bindingRevision":"7","kind":"%s","fields":{"value":%s}}
        """.formatted(name, kind, SPEC));
    node(name, "gewu.result.publish", """
        {"sourceNode":"%s","sourcePort":"row","structure":"ROW","ruleVersion":"v1","target":"%s",
         "kind":"%s","bindingRevision":"7","publish":"EVERY_RESULT",
         "fields":[{"source":"%s","name":"value","spec":%s}]}
        """.formatted(from, name, kind, source, SPEC));
    edge(from, "row", name, "result");
  }

  private void pressure() throws IOException {
    var config = examples("field-calculation");
    node("source", "asset.input", config.path("asset-input").toString());
    node("join", "asset.associate", config.path("same-asset").toString());
    node("calc", "field.arithmetic", config.path("field-arithmetic").toString());
    for (var role : List.of("inlet", "outlet")) edge("source", role, "join", role);
    edge("join", "row", "calc", "input");
    sink("point", "calc", "dp", "POINT");
    sink("http", "calc", "mid", "HTTP");
  }

  /** 回环联验共用编译入口。目录与授权为演练输入，包摘要来自本轮实际加载的 ZIP。 */
  public static void main(String[] args) throws Exception {
    var fixture = new SamplingCompilationTest();
    fixture.space = id(args[0]);
    fixture.snapshot = snapshot(fixture.space);
    var folder = Path.of(args[1]);
    fixture.pressure();
    fixture.targets.set(0, Files.readString(folder.resolve("scoped-target.json")));
    fixture.targets.set(1, fixture.targets.get(1).replace("plant", args[0]));
    for (int i = 0; i < fixture.nodes.size(); i++) {
      var node = fixture.nodes.get(i);
      var type = node.packageBinding().operatorType();
      var digest = PackageDigest.ofBytes(Files.readAllBytes(folder.resolve(type + ".zip")));
      fixture.nodes.set(i, new Node(node.nodeId(), new GraphPackageBinding(digest.value(), type, 1), node.configJson()));
    }
    var result = fixture.compile();
    assertTrue(result.issues().isEmpty(), result.issues().toString());
    Files.writeString(folder.resolve("scoped-pressure.json"), ExecutionPlanCodec.freeze(result.plan()).payload());
    Files.writeString(folder.resolve("snapshot.json"), new AssetBindingSnapshotJsonCodec().writeRoles(fixture.snapshot));
  }

  private void statistics() throws IOException {
    var config = examples("member-aggregation");
    node("group", "relation.group", config.path("dp-group").toString());
    node("stats", "collection.statistics", config.path("dp-stats").toString().replace("join", "group"));
    edge("calc", "row", "group", "member");
    edge("group", "members", "stats", "members");
    sink("summary", "stats", "mean", "HTTP");
  }

  private NodePlanner local(Map<Identity, Context> resources) {
    return new NodePlanner() {
      public Reply<Discovery> discover(Node node) {
        var config = CONFIG.canonicalize(node.configJson());
        var binding = node.packageBinding();
        var ports = ((PortDescriber) packages.get(binding.operatorType())).describePorts(new ConfigView(config.value()));
        var digest = PlanningFingerprint.of("node-resource-context-v1", resources.get(id(node.nodeId())));
        return new Reply<>("OK", new Discovery(node.nodeId(), binding, id("attempt"), config.json(),
            config.fingerprint(), ports, digest), List.of());
      }

      public Reply<Resolution> resolve(Discovery proof, InputContracts inputs) {
        var config = CONFIG.canonicalize(proof.canonicalConfigJson());
        var type = proof.binding().operatorType();
        var node = id(proof.nodeId());
        var context = new ResolveContext(node, REV, resources.get(node).resources(),
            Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1", "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1"),
            new ResolveContext.Binding(new PackageDigest(proof.binding().digest()), type, config.fingerprint()));
        var resolved = packages.get(type).resolve(context, new ConfigView(config.value()), inputs);
        return new Reply<>("OK", new Resolution(proof.binding(), proof.validationAttempt(), resolved), List.of());
      }
    };
  }

  private GraphPlanningProfile profile() {
    var approvals = new ArrayList<GraphPlanningProfile.Binding>();
    for (var node : nodes) {
      var role = switch (node.packageBinding().operatorType()) {
        case "asset.input" -> Role.SOURCE;
        case "gewu.result.publish" -> Role.SINK;
        default -> Role.OPERATOR;
      };
      var ref = SamplingAssets.requiresSnapshot(node.packageBinding().operatorType(), node.configJson())
          ? new GraphPlanningProfile.SamplingSnapshot("G1", "1", snapshot.ref().contentDigest().value()) : null;
      var binding = node.packageBinding();
      approvals.add(new GraphPlanningProfile.Binding(space.value(), binding.digest(), node.configJson(), role,
          role == Role.OPERATOR ? null : "sampling", role == Role.OPERATOR ? null : binding.digest(),
          Set.of(), false, false, false, ref));
    }
    var settings = new GraphPlanningProfile.Settings("sampling", Set.of("ordered"),
        Set.of("sampling"), Set.of("append", "EVERY_RESULT", "ON_CHANGE", "PERIODIC"), Set.of("default", "standard"),
        Map.of(Mode.KEY_BY, Set.of("ordered")), approvals, "1", null,
        Set.of(new GraphPlanningProfile.StateFormat(StateDescriptor.Kind.MAP, "public-value-json", "1")),
        null, null, Set.of("text"), false, null, null, null);
    return new GraphPlanningProfile(GraphDocuments.decode(GraphDocuments.write(settings),
        GraphPlanningProfile.Settings.class));
  }

  private GraphPointBindings.Result prepare(GraphPlanningProfile profile, Identity space, GraphPointBindings.Reader reader)
      throws InterruptedException {
    return new GraphPointBindings(reader, () -> "", () -> "[" + String.join(",", targets) + "]")
        .prepare("actor", space, new LogicalGraph(nodes, edges), profile.context(space),
            System.nanoTime() + 5_000_000_000L, profile);
  }

  private StagePlanner.Result compile() throws Exception {
    return compile("{}");
  }

  ExecutionPlan trialPlan(Map<String, PackageDigest> archives, boolean changed, boolean grouped) throws Exception {
    pressure();
    sink("change", "calc", "dp", "HTTP");
    sink("period", "calc", "dp", "HTTP");
    if (grouped) {
      statistics();
      targets.set(targets.size() - 1, targets.get(targets.size() - 1).replace("P101", "G1"));
    }
    nodes.replaceAll(node -> {
      var binding = node.packageBinding();
      if (!archives.isEmpty())
        binding = new GraphPackageBinding(archives.get(binding.operatorType()).value(), binding.operatorType(), 1);
      var config = node.configJson();
      config = switch (node.nodeId()) {
        case "change" -> config.replace("\"EVERY_RESULT\"", "\"ON_CHANGE\",\"compare\":[\"value\"]");
        case "period" -> config.replace("\"EVERY_RESULT\"", "\"PERIODIC\",\"periodMillis\":5000");
        case "http" -> changed ? config : config.replace("mid", "dp");
        default -> config;
      };
      return new Node(node.nodeId(), binding, config);
    });
    var compiled = compile();
    assertEquals(List.of(), compiled.issues());
    return compiled.plan();
  }

  /** 压差模板联验复用真实画布编译。来源取资产库快照，结果节点取表单原文。 */
  static SamplingResources releasePlan(MultiRoleSnapshot frozen, Map<String, PackageDigest> archives,
      String directory, JsonNode form, Path evidence, GraphDraftStore store, GraphActor actor,
      String graph, String expected) throws Exception {
    var fixture = new SamplingCompilationTest();
    fixture.snapshot = frozen;
    fixture.pressure();
    fixture.nodes.removeIf(n -> n.packageBinding().operatorType().equals(OutputTargets.OPERATOR));
    fixture.edges.removeIf(edge -> edge.to().portId().equals("result"));
    fixture.targets.clear();
    GraphDocuments.read(directory).forEach(row -> fixture.targets.add(row.toString()));
    form.get("outputs").forEach(config -> {
      var name = config.path("target").asString();
      fixture.node(name, OutputTargets.OPERATOR, config.toString());
      fixture.edge("calc", "row", name, "result");
    });
    fixture.nodes.replaceAll(node -> {
      var type = node.packageBinding().operatorType();
      return new Node(node.nodeId(), new GraphPackageBinding(archives.get(type).value(), type, 1), node.configJson());
    });
    var result = fixture.compile();
    assertEquals(List.of(), result.issues());
    var plan = result.plan();
    var view = GraphWorkbenchService.project(plan);
    var stored = GraphPlanStorage.store(new GraphWorkbenchService.Analysis("VALID", List.of(), List.of(), view), plan);
    var editor = GraphDocuments.write(Map.of("pointIntents", Map.of("point", form.get("intent"))));
    var input = GraphDocuments.input("save-" + expected, expected, "两泵压差", fixture.trialGraph(), editor);
    var receipt = store.save(actor, graph, input.saveId(), input.expected(), input.withAnalysis("VALID", stored));
    assertEquals("SAVED", receipt.outcome());
    assertEquals(receipt, store.query(actor, "SAVE", input.saveId()));
    var revision = new Revision(receipt.resultRevision());
    var saved = store.snapshot(actor, graph, revision);
    assertEquals(plan, GraphPlanStorage.plan(saved.analysisJson()));

    var client = mock(HttpPackagePlanningClient.class);
    when(client.bind(eq("actor"), eq(SPACE), anyMap(), any(Duration.class)))
        .thenAnswer(i -> fixture.local(i.getArgument(2)));
    var bindings = new GraphPointBindings((bearer, ref, remaining) -> frozen, () -> "", () -> directory);
    var service = new GraphWorkbenchService(store, null, null, client, new GraphSemanticAnalyzer(),
        new StagePlanner(), fixture.profile(), Duration.ofSeconds(10), bindings, null);
    var resources = service.samplingResources("actor", actor, graph, revision, plan, false);
    Files.writeString(evidence, GraphDocuments.write(Map.of(
        "graphJson", saved.graphJson(), "plan", view, "receipt", receipt)));
    return resources;
  }

  MultiRoleSnapshot trialSnapshot() { return snapshot; }
  String trialGraph() { return draftJson; }

  private StagePlanner.Result compile(String layout) throws Exception {
    draftJson = GraphDocuments.write(Map.of("nodes", nodes.stream().map(node -> Map.of(
        "nodeId", node.nodeId(), "packageDigest", node.packageBinding().digest(),
        "catalogGeneration", "1", "operatorType", node.packageBinding().operatorType(),
        "configJson", node.configJson())).toList(), "edges", edges));
    var graph = GraphDocuments.input("save", "1", "pressure", draftJson, layout).graph();
    var profile = profile();
    var calls = new ArrayList<SnapshotRef>();
    var prepared = prepare(profile, space, (bearer, ref, remaining) -> {
      assertEquals("actor", bearer);
      calls.add(ref);
      return snapshot;
    });
    assertEquals(List.of(snapshot.ref()), calls);
    var contexts = prepared.contexts();
    assertEquals(FrozenAssets.project(snapshot, Set.of("readPoints")), contexts.get(id("source")).resources().get(id("G1")));
    if (contexts.containsKey(id("group"))) {
      var expected = FrozenRelation.project(id("membership"), new ReadScope(space, Set.of(id("G1"))), snapshot,
          List.of(new FrozenRelation.Edge(id("P101"), id("G1"))), Map.of());
      assertEquals(expected, contexts.get(id("group")).resources().get(id("membership")));
    }
    var resolved = new GraphSemanticAnalyzer().analyze(graph, local(contexts), prepared.failures());
    return new StagePlanner().plan(resolved, profile.approved(space, resolved), List.of(), profile.capabilities(), Map.of(), contexts);
  }

  @Test void outputMembersAreExplicitAndBoundToTheFrozenDirectory() {
    var target = """
        {"spaceId":"plant","objectId":"G1","id":"remote","bindingRevision":"1","kind":"HTTP",
         "memberIds":["P101","P102"],"fields":{"value":{"type":"FLOAT64","unit":"MPa"}}}
        """;
    var config = GraphDocuments.read("""
        {"target":"remote","kind":"HTTP","bindingRevision":"1"}
        """);
    var binding = OutputTargets.resolve(OutputTargets.read("[" + target + "]", SPACE), config);
    assertEquals(Set.of(id("P101"), id("P102")), OutputObjects.allowed(binding));
    var moved = OutputTargets.resolve(OutputTargets.read("[" + target.replace("P102", "P103") + "]", SPACE), config);
    assertNotEquals(binding.contentDigest(), moved.contentDigest());
    for (var invalid : List.of(target.replace("P102", "P101"), target.replace("HTTP", "POINT"),
        target.replace("[\"P101\",\"P102\"]", "[]"))) {
      assertThrows(GraphException.class, () -> OutputTargets.read("[" + invalid + "]", SPACE));
    }
    var legacy = target.replace("\"memberIds\":[\"P101\",\"P102\"],", "");
    var single = OutputTargets.resolve(OutputTargets.read("[" + legacy + "]", SPACE), config);
    assertEquals(Set.of(id("G1")), OutputObjects.allowed(single));
  }

  @Test void compilesMemberRoutingAndIndependentSinks() throws Exception {
    pressure();
    statistics();
    var result = compile();
    assertTrue(result.issues().isEmpty(), result.issues().toString());
    assertEquals(8, result.plan().nodes().size());
    assertEquals(3, result.plan().nodes().stream().filter(node -> node.role() == Role.SINK).count());
    var plan = result.plan();
    var view = GraphWorkbenchService.project(plan);
    var saved = GraphPlanStorage.store(new GraphWorkbenchService.Analysis("VALID", List.of(), List.of(), view), plan);
    assertEquals(plan, GraphPlanStorage.plan(saved.toString()));
    assertEquals(view, GraphWorkbenchService.project(ExecutionPlanCodec.read(ExecutionPlanCodec.freeze(plan))));
    var routes = view.sampling().routes();
    assertEquals(8, routes.size());
    var group = routes.stream().filter(route -> route.edgeId().equals("group.member")).findFirst().orElseThrow();
    assertEquals("membership", group.relationId());
    assertEquals("group", group.keyDomain());
    assertEquals(Mode.KEY_BY, group.mode());
    assertEquals(List.of("group", "join"), view.sampling().nodes().stream()
        .filter(n -> n.maxBytesPerKey() == 16384).map(SamplingPlan.Node::nodeId).sorted().toList());
    assertEquals(6, GraphPlanStorage.attempts(plan).size());
    var publicPlan = GraphDocuments.write(view);
    assertFalse(publicPlan.contains("P101"));
    assertFalse(publicPlan.contains("device"));
    Files.writeString(Path.of("target", "sampling-plan.json"), publicPlan);
    Files.writeString(Path.of("target", "sampling-draft.json"), draftJson);
    Files.writeString(Path.of("target", "sampling-frozen.json"), ExecutionPlanCodec.freeze(plan).payload());
  }

  @Test void checksCurrentGrantsBeforeReturningFrozenPointIdentities() throws Exception {
    pressure();
    targets.set(0, targets.get(0).replace("\"kind\"", """
        "pointScope":{"pointCode":"dp","members":[{"assetId":"P101","businessPointId":"P101.dp",
          "inputs":[{"kind":"TRIGGER","role":"inlet","point":{"assetId":"P101","businessPointId":"P101.inlet"}},
                    {"kind":"VALUE","role":"outlet","point":{"assetId":"P101","businessPointId":"P101.outlet"}}]}]},"kind"
        """));
    var plan = compile().plan();
    var saved = GraphPlanStorage.store(new GraphWorkbenchService.Analysis("VALID", List.of(), List.of(),
        GraphWorkbenchService.project(plan)), plan);
    var prepared = new PreparedGraphSnapshot("pressure", draftJson, "{}", saved.toString(), "VALID");
    var actor = new GraphActor("tenant", "org", "plant", "user", "service", Long.MAX_VALUE, false);
    var authority = mock(GraphSaveCoordinator.class);
    var store = mock(GraphDraftStore.class);
    when(authority.authorize("actor", "plant", false)).thenReturn(actor);
    when(store.get(actor, "dp")).thenReturn(new GraphDraft("dp", "tenant", "org", "plant", "1", prepared));
    when(store.snapshot(actor, "dp", REV)).thenReturn(prepared);
    var points = new GraphPointBindings((token, ref, budget) -> snapshot, () -> "",
        () -> "[" + String.join(",", targets) + "]");
    var service = new GraphWorkbenchService(store, null, authority, null, null, null, profile(),
        Duration.ofSeconds(5), points, null);
    var report = service.pointInputs("actor", "plant", "dp", REV);
    assertEquals(plan.planFingerprint().value(), report.planFingerprint());
    assertEquals(Set.of(new GraphWorkbenchService.PointInput("source", "inlet", "P101", "P101.inlet"),
        new GraphWorkbenchService.PointInput("source", "outlet", "P101", "P101.outlet")), Set.copyOf(report.inputs()));
    assertThrows(GraphException.class, () -> service.pointInputs("actor", "plant", "dp", new Revision("2")));
    targets.set(0, targets.get(0).replace("P101.dp", "P101.other"));
    assertThrows(GraphException.class, () -> service.pointInputs("actor", "plant", "dp", REV));
    targets.clear();
    assertThrows(GraphException.class, () -> service.pointInputs("actor", "plant", "dp", REV));
  }

  @Test void layoutAndInputOrderAreNotExecutionSemantics() throws Exception {
    pressure();
    var first = compile().plan();
    Collections.reverse(nodes);
    Collections.reverse(edges);
    var moved = compile("{\"positions\":{\"source\":{\"x\":180,\"y\":60}}}").plan();
    assertEquals(ExecutionPlanCodec.freeze(first), ExecutionPlanCodec.freeze(moved));
    assertEquals(GraphWorkbenchService.project(first), GraphWorkbenchService.project(moved));

    // 同单位、同类型的两个业务字段交换目标。角色和阶段不变，两个输出的语义都必须变化。
    nodes.replaceAll(n -> switch (n.nodeId()) {
      case "point" -> new Node(n.nodeId(), n.packageBinding(), n.configJson().replace("dp", "mid"));
      case "http" -> new Node(n.nodeId(), n.packageBinding(), n.configJson().replace("mid", "dp"));
      default -> n;
    });
    var swapped = compile().plan();
    assertEquals(first.stages(), swapped.stages());
    assertNotEquals(first.graphFingerprint(), swapped.graphFingerprint());
    assertNotEquals(first.planningInputFingerprint(), swapped.planningInputFingerprint());
    assertNotEquals(first.planFingerprint(), swapped.planFingerprint());
    assertEquals(Map.of("point", "mid", "http", "dp"), mappedFields(swapped));
    Files.writeString(Path.of("target", "sampling-differences.json"), GraphDocuments.write(Map.of(
        "original", first.planFingerprint().value(), "moved", moved.planFingerprint().value(),
        "swapped", swapped.planFingerprint().value(), "before", mappedFields(first), "after", mappedFields(swapped))));
  }

  private static Map<String, String> mappedFields(ExecutionPlan plan) {
    var result = new TreeMap<String, String>();
    for (var route : SamplingPlan.compile(plan).routes()) {
      for (var field : route.fields()) {
        if ("value".equals(field.targetField())) result.put(route.toNode(), field.fieldId());
      }
    }
    return result;
  }

  @Test void missingApprovalRevocationAndUnavailableReadsStayDistinct() throws Exception {
    pressure();
    statistics();
    var profile = profile();
    var crossSpace = prepare(profile, id("outside"), (token, ref, budget) -> fail());
    assertEquals("SAMPLING_SNAPSHOT_REQUIRED", crossSpace.failures().get("source").code());
    assertEquals("TARGET_SCOPE_DENIED", crossSpace.failures().get("http").code());
    var offline = prepare(profile, SPACE, (token, ref, budget) -> { throw new IOException(); });
    assertEquals("NODE_RESOLUTION_UNAVAILABLE", offline.failures().get("group").code());
    targets.remove(1);
    var revoked = compile();
    assertNull(revoked.plan());
    assertTrue(revoked.issues().stream().anyMatch(issue -> "TARGET_SCOPE_DENIED".equals(issue.code())
        && "http".equals(issue.nodeId()) && "result".equals(issue.portId())), revoked.issues().toString());
    Files.writeString(Path.of("target", "sampling-rejections.json"), GraphDocuments.write(Map.of(
        "crossSpace", crossSpace.failures(), "offline", offline.failures(), "revoked", revoked.issues())));
  }

  @Test void swappedSourcePortsAreRejectedAtTheActualEdge() throws Exception {
    pressure();
    edges.set(0, new Edge("join.inlet", new Endpoint("source", "outlet"), new Endpoint("join", "inlet")));
    var result = compile();
    assertNull(result.plan());
    assertTrue(result.issues().contains(new StagePlanner.Issue("INPUT_FIELD_MISSING", "join", "join.inlet", "inlet")),
        result.issues().toString());
  }

  @Test void explainsStableLinksAndOnlyTheConsumersOfTheRemovedColumn() throws Exception {
    pressure();
    statistics();
    var plan = compile().plan();
    var input = GraphDocuments.input("original", "1", "pressure", draftJson, "{}");
    var saved = GraphPlanStorage.store(new GraphWorkbenchService.Analysis("VALID", List.of(), List.of(),
        GraphWorkbenchService.project(plan)), plan);
    var base = input.withAnalysis("VALID", saved);
    var user = new GraphActor("tenant", "org", "plant", "editor", "workbench", Long.MAX_VALUE, true);
    var access = mock(GraphSaveCoordinator.class);
    var drafts = mock(GraphDraftStore.class);
    var client = mock(HttpPackagePlanningClient.class);
    when(access.authorize("actor", "plant", true)).thenReturn(user);
    when(drafts.get(user, "pressure")).thenReturn(new GraphDraft("pressure", "tenant", "org", "plant", "1", base));
    when(client.bind(eq("actor"), eq(SPACE), anyMap(), any(Duration.class)))
        .thenAnswer(invocation -> local(invocation.getArgument(2)));
    var resources = new GraphPointBindings((bearer, ref, remaining) -> snapshot, () -> "",
        () -> "[" + String.join(",", targets) + "]");
    var service = new GraphWorkbenchService(drafts, null, access, client, new GraphSemanticAnalyzer(),
        new StagePlanner(), profile(), Duration.ofSeconds(10), resources, null);

    Collections.reverse(nodes);
    Collections.reverse(edges);
    compile();
    var renamed = GraphDocuments.input("renamed", "1", "泵站压差", draftJson, """
        {"labels":{"source":"同名","join":"同名"}}
        """);
    var report = service.explain("actor", "plant", "pressure", renamed);
    assertEquals(service.preview("actor", "plant", "pressure", renamed), report.preview());
    assertEquals(plan.planFingerprint().value(), report.baselinePlanFingerprint());
    assertEquals(report.baselinePlanFingerprint(), report.preview().analysis().plan().planFingerprint());
    assertEquals(8, report.links().size());
    assertTrue(report.links().stream().allMatch(link -> link.status().equals("CONNECTED")));
    var point = report.links().stream().filter(link -> link.edge().edgeId().equals("point.result")).findFirst().orElseThrow();
    assertNotNull(point.sourceRole());
    assertNotNull(point.targetRole());
    assertEquals(List.of("dp"), point.requiredFields());
    assertTrue(report.impacts().isEmpty());
    assertNull(report.firstBlocker());
    assertEquals(1, report.inputs().get(0).denominator());
    assertEquals(2, report.inputs().get(0).bindings().size());
    assertFalse(GraphDocuments.write(report).contains("payloadDigest"));
    Files.writeString(Path.of("target", "graph-renamed.json"), GraphDocuments.write(report));

    var edit = GraphDocuments.read(renamed.graphJson());
    for (var node : edit.get("nodes")) {
      if (!"calc".equals(node.get("nodeId").asString())) continue;
      var config = GraphDocuments.read(node.get("configJson").asString());
      ((tools.jackson.databind.node.ArrayNode) config.get("formulas")).remove(0);
      ((tools.jackson.databind.node.ObjectNode) node).put("configJson", config.toString());
    }
    var removed = GraphDocuments.input("removed", "1", "泵站压差", edit.toString(), "{}");
    var invalid = service.explain("actor", "plant", "pressure", removed);
    assertNull(invalid.preview().analysis().plan());
    assertEquals("INPUT_FIELD_MISSING", invalid.firstBlocker().code());
    assertEquals("dp", invalid.firstBlocker().fieldPath());
    assertEquals(List.of("group.member", "point.result"), invalid.impacts().stream()
        .filter(i -> i.reason().equals("FIELD_REMOVED") && i.fields().equals(List.of("dp")))
        .map(i -> i.edge().edgeId()).toList());
    assertEquals(List.of("group", "stats", "summary"), invalid.impacts().get(0).affectedNodes());
    assertTrue(invalid.impacts().stream().noneMatch(i -> i.affectedNodes().contains("http")));
    Files.writeString(Path.of("target", "graph-removed.json"), GraphDocuments.write(invalid));
    assertEquals(report, service.explain("actor", "plant", "pressure", renamed));

    var missing = GraphDocuments.input("detached", "1", "泵站压差",
        renamed.graphJson().replace("\"portId\":\"outlet\"", "\"portId\":\"deleted\""), "{}");
    var detached = service.explain("actor", "plant", "pressure", missing);
    assertTrue(detached.links().stream().anyMatch(link -> link.status().equals("PORT_MISSING")
        && link.edge().edgeId().equals("join.outlet")));
    assertEquals("EDGE_SOURCE_PORT_NOT_FOUND", detached.firstBlocker().code());
    assertTrue(detached.impacts().stream().noneMatch(i -> i.reason().equals("FIELD_REMOVED")));

    var old = new GraphDraft("pressure", "tenant", "org", "plant", "1", base);
    var changed = new GraphDraft("pressure", "tenant", "org", "plant", "2", base);
    when(drafts.get(user, "pressure")).thenReturn(old, changed);
    assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class,
        () -> service.explain("actor", "plant", "pressure", renamed)).code());
  }

  @Test void previewRechecksCurrentBindingsWithoutExposingTheFrozenPayload() throws Exception {
    pressure();
    statistics();
    var expected = compile().plan();
    var user = new GraphActor("tenant", "org", "plant", "editor", "workbench", Long.MAX_VALUE, true);
    var access = mock(GraphSaveCoordinator.class);
    var drafts = mock(GraphDraftStore.class);
    var client = mock(HttpPackagePlanningClient.class);
    when(access.authorize("actor", "plant", true)).thenReturn(user);
    when(drafts.get(user, "pressure")).thenReturn(new GraphDraft("pressure", "tenant", "org", "plant", "1", null));
    when(client.bind(eq("actor"), eq(SPACE), anyMap(), any(Duration.class)))
        .thenAnswer(invocation -> local(invocation.getArgument(2)));
    var resources = new GraphPointBindings((bearer, ref, remaining) -> snapshot, () -> "",
        () -> "[" + String.join(",", targets) + "]");
    var service = new GraphWorkbenchService(drafts, null, access, client, new GraphSemanticAnalyzer(),
        new StagePlanner(), profile(), Duration.ofSeconds(10), resources, null);

    var input = GraphDocuments.input("save", "1", "pressure", draftJson, "{}");
    var accepted = service.preview("actor", "plant", "pressure", input);
    assertEquals("VALID", accepted.analysis().status());
    assertEquals(GraphWorkbenchService.project(expected), accepted.analysis().plan());
    assertFalse(GraphDocuments.write(accepted).contains("P101"));
    targets.remove(1);
    var rejected = service.preview("actor", "plant", "pressure", input);
    assertEquals("INVALID", rejected.analysis().status());
    assertNull(rejected.analysis().plan());
    assertTrue(rejected.analysis().diagnostics().contains(new GraphWorkbenchService.Issue(
        "TARGET_SCOPE_DENIED", "ERROR", "http", null, "result", "target")));
    Files.writeString(Path.of("target", "sampling-preview-errors.json"),
        GraphDocuments.write(rejected.analysis().diagnostics()));
  }

  @Test void cannotSubstituteAnotherNodesAuthorizationAfterResolution() throws Exception {
    pressure();
    var graph = new LogicalGraph(nodes, edges);
    var profile = profile();
    var contexts = new HashMap<>(prepare(profile, SPACE, (user, ref, budget) -> snapshot).contexts());
    var resolved = new GraphSemanticAnalyzer().analyze(graph, local(contexts));
    contexts.put(id("http"), contexts.get(id("point")));
    var result = new StagePlanner().plan(resolved, profile.approved(SPACE, resolved), List.of(),
        profile.capabilities(), Map.of(), contexts);
    assertNull(result.plan());
    assertEquals(List.of(new StagePlanner.Issue("SAMPLING_CONTEXT_MISMATCH", "http", null, null)), result.issues());
  }

  private static ExecutionPlan replace(ExecutionPlan plan, NodeSpec replacement) {
    var nodes = plan.nodes().stream().map(node -> node.resolved().nodeId().equals(replacement.resolved().nodeId())
        ? replacement : node).toList();
    return new ExecutionPlan(plan.rules(), plan.graphFingerprint(), plan.planningInputFingerprint(),
        plan.planFingerprint(), nodes, plan.stages(), plan.exchanges(), plan.terminals());
  }

  @Test void freezeRechecksStateBudgetAndMembershipOrigin() throws Exception {
    pressure();
    statistics();
    var plan = compile().plan();
    var group = plan.nodes().stream().filter(n -> n.resolved().nodeId().equals(id("group"))).findFirst().orElseThrow();
    var node = group.resolved();
    var state = node.stateDescriptors().get(0);
    var excessive = new StateDescriptor(state.nodeId(), state.stateName(), state.kind(), state.keySemantics(),
        state.valueSchema(), state.mapKeySchema(), state.namespaceSchema(), state.codecId(),
        state.stateFormatVersion(), state.cleanupPolicy(), new StateDescriptor.ResourceLimit(Long.MAX_VALUE, 1));
    var invalid = new ResolvedNode(node.nodeId(), node.operatorType(), node.packageDigest(), node.canonicalConfig(),
        node.configFingerprint(), node.portShape(), node.outputContracts(), List.of(excessive), node.requirements(),
        node.fixedDependencies(), node.requiredCapabilities(), node.diagnostics());
    var oversized = new NodeSpec(invalid, group.catalogGeneration(), group.validationAttempt(), group.role(),
        group.connector(), group.resourceContextFingerprint(), group.resourceSnapshots());
    var over = assertThrows(SamplingPlan.Rejected.class, () -> ExecutionPlanCodec.freeze(replace(plan, oversized)));
    assertEquals("SAMPLING_STATE_LIMIT", over.getMessage());
    assertEquals("group", over.nodeId);

    var relation = group.resourceSnapshots().get(id("membership"));
    var description = new HashMap<>(relation.description().values());
    description.put("bindingDigest", new TextValue("sha256:" + "0".repeat(64)));
    var changed = new ResourceSnapshot(relation.resourceId(), relation.kind(), relation.contentDigest(),
        new ObjectValue(description), relation.permittedActions());
    var wrong = new NodeSpec(node, group.catalogGeneration(), group.validationAttempt(), group.role(), group.connector(),
        group.resourceContextFingerprint(), Map.of(changed.resourceId(), changed));
    var mismatch = assertThrows(SamplingPlan.Rejected.class, () -> ExecutionPlanCodec.freeze(replace(plan, wrong)));
    assertEquals("SAMPLING_MEMBERSHIP_MISMATCH", mismatch.getMessage());
    assertEquals("group.member", mismatch.edgeId);
  }

  @Test void freezesBothTargets() throws Exception {
    pressure();
    var result = compile();
    assertTrue(result.issues().isEmpty(), result.issues().toString());
    var plan = result.plan();
    assertEquals(Map.of("point", "dp", "http", "mid"), mappedFields(plan));
    var writes = new TreeMap<String, String>();
    for (var node : SamplingPlan.compile(plan).nodes()) {
      if (node.role() == Role.SINK) {
        var write = node.writes().get(0);
        assertEquals(node.nodeId(), write.resourceId());
        writes.put(node.nodeId(), write.action());
      }
    }
    assertEquals(Map.of("http", "result.publish", "point", "point.write"), writes);
    assertEquals(2, plan.nodes().stream().filter(node -> node.role() == Role.SINK)
        .mapToInt(node -> node.resourceSnapshots().size()).sum());
  }
}
