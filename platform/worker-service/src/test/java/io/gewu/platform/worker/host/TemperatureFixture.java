package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 测试宿主只替代目录授权和计划发布。沿用旧图配置，用本轮真实来源和包内 Planner 重新冻结。 */
public record TemperatureFixture(ExecutionPlanCodec.Frozen plan, AssetBindingSnapshot snapshot,
                                 ResourceSnapshot destination, Map<PackageDigest, Path> archives) {
  private static Identity id(String name) { return new Identity(name); }

  public static TemperatureFixture freeze(Path workspace, Identity source) throws Exception {
    var json = JsonMapper.builder().build();
    var draft = json.readTree(Files.readString(Path.of(
        "../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json")));
    var codec = new AssetBindingSnapshotJsonCodec();
    var ref = new SnapshotRef(id("plant-a"), id("G1"), new Revision("1"),
        new PackageDigest(draft.at("/snapshot/contentDigest").asString()));
    var original = codec.read(Files.readString(Path.of(
        "../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json")), ref,
        new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
    var old = original.stream().ref();
    var stream = new DataStreamContract.StreamRef(old.spaceId(), source, old.streamId(),
        old.streamRevision(), old.parserRevision());
    var snapshot = codec.freeze(ref.groupId(), ref.revision(), new DataStreamContract(1, stream,
        original.stream().fields()), original.template(), original.members(), original.bindings());
    ((ObjectNode) draft.get("snapshot")).put("contentDigest", snapshot.ref().contentDigest().value());
    ((ObjectNode) draft.at("/nodes/input/config")).put("sourceInstanceId", source.value());
    var relation = PointResources.relation(snapshot, Set.of("group.read", "stream.read"));
    var destination = new ResourceSnapshot(id("A"), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        PackageDigest.ofBytes("A/7".getBytes(UTF_8)), new ObjectValue(Map.of("bindingRevision", new TextValue("7"))),
        Set.of("result.publish"));

    var archives = new HashMap<PackageDigest, Path>();
    var nodes = new ArrayList<NodeSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var stages = new ArrayList<StageSpec>();
    var roles = List.of(Role.SOURCE, Role.OPERATOR, Role.OPERATOR, Role.SINK);
    try (var owner = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory(workspace, "plan-"))) {
      for (var name : List.of("input", "associate", "mean", "output")) {
        int i = nodes.size();
        var row = draft.at("/nodes/" + name);
        var file = Path.of("../operator-examples/group-temperature/target/packages",
            row.get("packageId").asString() + "-1.0.0.zip");
        var digest = new PackageDigest(Files.readString(Path.of(file + ".digest")).trim());
        assertEquals(digest, PackageDigest.ofBytes(Files.readAllBytes(file)));
        archives.put(digest, file);
        var config = (ObjectNode) row.get("config");
        if (i < 2) config.set("snapshot", draft.get("snapshot"));
        var normalized = new ConfigurationJsonCodec().canonicalize(config.toString());
        var material = switch (i) {
          case 0, 1 -> Map.of(ref.groupId(), relation);
          case 3 -> Map.of(id("A"), destination);
          default -> Map.<Identity, ResourceSnapshot>of();
        };
        var inputs = new HashMap<String, List<InputContracts.Binding>>();
        if (i > 0) {
          var edge = draft.get("edges").get(i - 1);
          var port = edge.at("/from/portId").asString();
          var previous = nodes.get(i - 1).resolved();
          inputs.put(edge.at("/to/portId").asString(), List.of(new InputContracts.Binding(
              id(edge.get("edgeId").asString()), previous.nodeId(), port, previous.outputContracts().get(port))));
        }
        try (var zip = new ZipFile(file.toFile())) {
          var manifest = PassiveOperatorLoader.manifest(zip);
          var loader = PassiveOperatorLoader.factory(zip, manifest.backend(), owner).getClass().getClassLoader();
          try (var invocation = new PluginInvocationScope(loader)) {
            var planner = Class.forName(manifest.backend().plannerClass(), true, loader)
                .asSubclass(OperatorPlanner.class).getConstructor().newInstance();
            var binding = new ResolveContext.Binding(digest, manifest.operatorType(), normalized.fingerprint());
            var context = new ResolveContext(id(name), new Revision("1"), material, Set.of("KEYED_STATE_V1"), binding);
            var resolved = planner.resolve(context, new ConfigView(normalized.value()), new InputContracts(inputs));
            Connector connector = roles.get(i) == Role.OPERATOR ? null : new Connector(
                id(i == 0 ? "point-input-v1" : "receipt-output-v1"), normalized.fingerprint());
            nodes.add(new NodeSpec(resolved, new Revision("1"), id("check-" + name), roles.get(i), connector,
                PlanningFingerprint.of("resources-v1", material)));
          }
        }
      }
    }

    for (int i = 0; i < nodes.size(); i++) {
      var node = nodes.get(i).resolved();
      var in = new ArrayList<PortMapping>();
      var out = new ArrayList<PortMapping>();
      if (i > 0) {
        var edge = draft.get("edges").get(i - 1);
        var previous = nodes.get(i - 1).resolved();
        var from = new PortRef(previous.nodeId(), id(edge.at("/from/portId").asString()));
        var to = new PortRef(node.nodeId(), id(edge.at("/to/portId").asString()));
        var spec = new EdgeSpec(id(edge.get("edgeId").asString()), from, to,
            previous.outputContracts().get(from.portId().value()));
        exchanges.add(new ExchangeSpec(spec.edgeId(), spec, from.nodeId(), to.nodeId(), from.portId(),
            to.portId(), i == 1 ? Mode.KEY_BY : Mode.FORWARD, node.requirements().partition(),
            node.requirements().orderingProfile()));
        in.add(new PortMapping(to.portId(), to, spec.edgeId()));
      }
      if (i < nodes.size() - 1) {
        var edge = draft.get("edges").get(i);
        var port = id(edge.at("/from/portId").asString());
        out.add(new PortMapping(port, new PortRef(node.nodeId(), port), id(edge.get("edgeId").asString())));
      }
      stages.add(new StageSpec(node.nodeId(), List.of(node.nodeId()), roles.get(i), node.requirements(),
          in, out, List.of()));
    }
    var graph = PackageDigest.ofBytes(draft.toString().getBytes(UTF_8));
    var fingerprint = PlanningFingerprint.of("temperature-fixture",
        List.of(graph, nodes.stream().map(NodeSpec::resolved).toList()));
    var plan = new ExecutionPlan(id("group-temperature-v1"), graph, snapshot.ref().contentDigest(), fingerprint,
        nodes, stages, exchanges, List.of());
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertEquals(plan, ExecutionPlanCodec.read(frozen));
    return new TemperatureFixture(frozen, snapshot, destination, Map.copyOf(archives));
  }
}
