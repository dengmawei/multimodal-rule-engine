package io.gewu.platform.workbench.graph.temperature;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.workbench.graph.temperature.TemperaturePorts.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer.*;
import io.gewu.platform.workbench.graph.application.StagePlanner;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 离线包规划回执样例。只向真实图分析和阶段规划提供声明，不能签发包引用或运行授权。 */
record TemperaturePlan(Snapshot snapshot, Map<String, Node> nodes, List<LogicalGraph.Edge> edges)
    implements NodePlanner {
  static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity ORDER = new Identity("ordered");
  private static final Identity TIME = NodeRequirements.Time.POINT_EVENT_TIME_MS_V1;
  private static final Identity PUBLICATION = new Identity("every-result");
  private static final Identity RESOURCE = new Identity("standard");
  private static final Identity SOURCE = new Identity("point-input-v1");
  private static final Identity SINK = new Identity("receipt-output-v1");

  record Snapshot(String spaceId, String groupId, String revision, String contentDigest) {}

  record Node(String packageId, String packageVersion, String operatorType, String digest, long generation,
      String validationAttempt, int sdkMajor, ObjectNode config) {
    GraphPackageBinding binding() {
      return new GraphPackageBinding(digest, operatorType, generation);
    }
  }

  static String resource(String path) throws IOException {
    try (var in = TemperaturePlan.class.getResourceAsStream(path)) {
      return new String(Objects.requireNonNull(in, path).readAllBytes(), UTF_8);
    }
  }

  static TemperaturePlan fixed() throws IOException {
    return JSON.readValue(resource("/group-temperature-plan/v1/plan.json"), TemperaturePlan.class);
  }

  SnapshotRef snapshotRef() {
    return new SnapshotRef(new Identity(snapshot.spaceId()), new Identity(snapshot.groupId()),
        new Revision(snapshot.revision()), new PackageDigest(snapshot.contentDigest()));
  }

  TemperaturePlan withConfig(String node, String edited) {
    var tree = (ObjectNode) JSON.valueToTree(this);
    ((ObjectNode) tree.at("/nodes/" + node)).set("config", JSON.readTree(edited));
    return JSON.treeToValue(tree, TemperaturePlan.class);
  }

  LogicalGraph graph() {
    var drafts = nodes.entrySet().stream().map(entry -> {
      String id = entry.getKey();
      var node = entry.getValue();
      var config = node.config().deepCopy();
      if (usesSnapshot(id)) config.set("snapshot", JSON.valueToTree(snapshot));
      return new LogicalGraph.Node(id, node.binding(), config.toString());
    }).toList();
    return new LogicalGraph(drafts, edges);
  }

  private static boolean usesSnapshot(String id) {
    return id.equals("input") || id.equals("associate");
  }

  @Override
  public Reply<Discovery> discover(LogicalGraph.Node node) {
    var locked = nodes.get(node.nodeId());
    if (!locked.binding().equals(node.packageBinding())) return new Reply<>("PACKAGE_MISMATCH", null, List.of());

    var config = new ConfigurationJsonCodec().canonicalize(node.configJson());
    var resources = usesSnapshot(node.nodeId()) ? List.of(snapshotRef()) : List.of();
    return new Reply<>("OK", new Discovery(node.nodeId(), locked.binding(), new Identity(locked.validationAttempt()),
        config.json(), config.fingerprint(), PORTS.get(node.nodeId()),
        PlanningFingerprint.of("resources-v1", resources)), List.of());
  }

  @Override
  public Reply<Resolution> resolve(Discovery proof, InputContracts inputs) {
    var id = proof.nodeId();
    var owner = new Identity(id);
    boolean source = id.equals("input");
    boolean collects = id.equals("associate");
    var partition = source ? new NodeRequirements.Partition(new Identity("assets"), ASSET)
        : new NodeRequirements.Partition(new Identity("groups"), GROUP);
    var requirements = new NodeRequirements(partition, new NodeRequirements.Time(EVENT_TIME, TIME, false, false),
        ORDER, NodeRequirements.AsyncMode.NONE, Set.of(APPEND), PUBLICATION, RESOURCE);
    // 15 秒是每条读数在触发时刻的业务有效期。整组状态不能由物理 TTL 一起清空。
    List<StateDescriptor> states = collects ? List.of(new StateDescriptor(owner, "latestByAsset",
        StateDescriptor.Kind.MAP, GROUP, MEMBER, ValueType.Primitive.STRING, null, SampleState.CODEC_ID,
        new Revision("1"), StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(16384, 2)))
        : List.of();
    var config = new ConfigurationJsonCodec().canonicalize(proof.canonicalConfigJson());
    var resolved = new ResolvedNode(owner, proof.binding().operatorType(), new PackageDigest(proof.binding().digest()),
        new ConfigView(config.value()), config.fingerprint(), proof.ports(), OUTPUTS.get(id), states, requirements,
        usesSnapshot(id) ? Map.of(snapshotRef().groupId(), snapshotRef().contentDigest()) : Map.of(),
        collects ? Set.of("KEYED_STATE_V1") : Set.of(), List.of());
    return new Reply<>("OK", new Resolution(proof.binding(), proof.validationAttempt(), resolved), List.of());
  }

  static StagePlanner.Capabilities capabilities() {
    var format = new StagePlanner.StateFormat(StateDescriptor.Kind.MAP, SampleState.CODEC_ID, new Revision("1"));
    return new StagePlanner.Capabilities(new Identity("group-temperature-v1"), Set.of(ORDER), Set.of(TIME),
        Set.of(PUBLICATION), Set.of(RESOURCE), Set.of(NodeRequirements.AsyncMode.NONE), Set.of(format), Set.of(APPEND),
        Map.of(Mode.KEY_BY, Set.of(ORDER), Mode.FORWARD, Set.of(ORDER)), Set.of(), Set.of(SOURCE, SINK),
        Set.of(ASSET.encoding(), GROUP.encoding()), false);
  }

  StagePlanner.Result plan(GraphSemanticAnalyzer.Result analysis, StagePlanner.Capabilities host) {
    var evidence = Map.of(
        "input", new StagePlanner.NodeEvidence(Role.SOURCE, connector("input", SOURCE), false, false, Set.of(), false),
        "associate", new StagePlanner.NodeEvidence(Role.OPERATOR, null, false, false, Set.of("members"), false),
        "mean", new StagePlanner.NodeEvidence(Role.OPERATOR, null, false, false, Set.of("average"), false),
        "output", new StagePlanner.NodeEvidence(Role.SINK, connector("output", SINK), false, false, Set.of(), false));
    return new StagePlanner().plan(analysis, evidence, List.of(), host);
  }

  private Connector connector(String node, Identity profile) {
    var config = new ConfigurationJsonCodec().canonicalize(nodes.get(node).config().toString());
    return new Connector(profile, PlanningFingerprint.of("connector-v1", List.of(profile, config.fingerprint())));
  }

  ExecutionPlan compile() throws InterruptedException {
    var analysis = new GraphSemanticAnalyzer().analyze(graph(), this);
    var result = plan(analysis, capabilities());
    if (result.plan() == null) throw new AssertionError(result.issues());
    return result.plan();
  }

  /** 仅在两份计划分别通过存储校验后比较。物理调度信息在计划外，不能以指纹相同替代逐项核对。 */
  static List<String> differences(ExecutionPlan expected, ExecutionPlan actual) {
    var changes = new ArrayList<String>();
    var indexed = new HashMap<Identity, NodeSpec>();
    actual.nodes().forEach(node -> indexed.put(node.resolved().nodeId(), node));
    for (var fixed : expected.nodes()) {
      var id = fixed.resolved().nodeId();
      var found = indexed.remove(id);
      if (found == null) changes.add(id.value() + ".missing");
      else if (!fixed.resolved().canonicalConfig().equals(found.resolved().canonicalConfig())) {
        changes.add(id.value() + ".config");
      } else if (!fixed.equals(found)) changes.add(id.value() + ".declaration");
    }
    indexed.keySet().forEach(id -> changes.add(id.value() + ".unexpected"));
    if (!expected.graphFingerprint().equals(actual.graphFingerprint())) changes.add("graphFingerprint");
    if (!expected.planningInputFingerprint().equals(actual.planningInputFingerprint())) changes.add("planningInputFingerprint");
    if (!expected.planFingerprint().equals(actual.planFingerprint())) changes.add("planFingerprint");
    if (!expected.rules().equals(actual.rules())) changes.add("rules");
    if (!expected.stages().equals(actual.stages())) changes.add("stages");
    if (!expected.exchanges().equals(actual.exchanges())) changes.add("exchanges");
    if (!expected.terminals().equals(actual.terminals())) changes.add("terminals");
    return changes;
  }
}
