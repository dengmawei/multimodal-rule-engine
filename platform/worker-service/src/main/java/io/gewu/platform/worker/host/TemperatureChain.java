package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionSnapshot;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.host.TemperatureWorker.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.ZipFile;

/** 单组单分区的同步链。原文只经冻结包求值，候选状态和交付意图由调度器同批提交。 */
final class TemperatureChain implements Processor<Map<String, String>> {
  private static final List<String> TYPES = List.of("gewu.point.input", "gewu.member.association",
      "gewu.set.mean", "gewu.result.output");
  private record Loaded(ResolvedNode node, Operator operator, OperatorExecutionContext context) {}
  private final List<Loaded> nodes = new ArrayList<>();
  private final List<EdgeSpec> edges = new ArrayList<>();
  private final AssetBindingSnapshot snapshot;
  private final Grant grant;
  private final StateDescriptor members;

  TemperatureChain(Grant grant, Host host, PassiveOperatorLoader.OwnedPreparation resources) throws Exception {
    this.grant = grant;
    var plan = ExecutionPlanCodec.read(grant.plan());
    PointAdmission.requireTemperatureChain(plan);
    var scope = PointAdmission.scope(plan, grant.compute().partition().spaceId().value());
    snapshot = grant.snapshot();
    new AssetBindingSnapshotJsonCodec().write(snapshot);
    require(scope.reference().equals(snapshot.ref())
        && scope.members().equals(snapshot.members().stream().map(Identity::value).toList())
        && snapshot.members().size() == 2 && plan.stages().size() == 4
        && plan.exchanges().size() == 3 && plan.terminals().isEmpty());
    require(plan.stages().get(0).stageId().equals(grant.intake().partition().stageId())
        && plan.stages().get(1).stageId().equals(grant.compute().partition().stageId()));
    var group = snapshot.ref().groupId();
    var target = grant.binding().target();
    var relation = PointResources.relation(snapshot, Set.of("group.read", "stream.read"));
    var ordered = new ArrayList<NodeSpec>();
    for (var type : TYPES) {
      var spec = plan.nodes().stream().filter(n -> type.equals(n.resolved().operatorType())).findFirst().orElseThrow();
      int i = ordered.size();
      require(plan.stages().get(i).nodeIds().equals(List.of(spec.resolved().nodeId()))
          && spec.role() == (i == 0 ? Role.SOURCE : i == 3 ? Role.SINK : Role.OPERATOR));
      if (i > 0) {
        var from = ordered.get(i - 1).resolved().nodeId();
        var link = plan.exchanges().stream().filter(e -> e.edge().from().nodeId().equals(from)).findFirst().orElseThrow();
        require(link.edge().to().nodeId().equals(spec.resolved().nodeId())
            && link.mode() == (i == 1 ? Mode.KEY_BY : Mode.FORWARD));
        edges.add(link.edge());
      }
      ordered.add(spec);
    }
    var sink = ordered.get(3).resolved();
    var config = sink.canonicalConfig().value();
    var binding = new ObjectValue(Map.of("id", new TextValue(target.targetId().value()),
        "bindingRevision", new TextValue(target.bindingVersion().value())));
    require(grant.destination().kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
        && grant.destination().permittedActions().contains("result.publish")
        && config.field("targets").value().equals(new ListValue(List.of(binding)))
        && config.field("ruleVersion").value().equals(new TextValue(grant.compute().partition().version().value()))
        && sink.fixedDependencies().equals(Map.of(target.targetId(), grant.destination().contentDigest()))
        && grant.destination().resourceId().equals(target.targetId()));
    var descriptors = ordered.get(1).resolved().stateDescriptors();
    require(descriptors.size() == 1 && ordered.stream().mapToInt(n -> n.resolved().stateDescriptors().size()).sum() == 1);
    members = descriptors.get(0);
    require(members.nodeId().equals(ordered.get(1).resolved().nodeId()));

    for (int i = 0; i < ordered.size(); i++) {
      var material = switch (i) {
        case 0, 1 -> Map.of(group, relation);
        case 3 -> Map.of(target.targetId(), grant.destination());
        default -> Map.<Identity, ResourceSnapshot>of();
      };
      nodes.add(load(ordered.get(i), material, host, resources));
    }
    require(nodes.get(0).operator() instanceof PointInput && nodes.get(3).operator() instanceof ReceiptOutput);
  }

  private Loaded load(NodeSpec spec, Map<Identity, ResourceSnapshot> material, Host host,
                      PassiveOperatorLoader.OwnedPreparation resources) throws Exception {
    host.require(grant);
    var node = spec.resolved();
    var archive = resources.file(".zip");
    Files.write(archive, host.archive(grant, spec));
    if (!node.packageDigest().equals(PackageDigest.ofBytes(Files.readAllBytes(archive))))
      throw new SecurityException("WORKER_PACKAGE_DIGEST_MISMATCH");

    try (var zip = new ZipFile(archive.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      require(node.operatorType().equals(manifest.operatorType())
          && ManifestCapabilityRegistry.deploymentRequirements(manifest).equals(node.requiredCapabilities())
          && Set.of("KEYED_STATE_V1").containsAll(node.requiredCapabilities()));
      var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), resources);
      var loader = factory.getClass().getClassLoader();
      var context = new OperatorExecutionContext(grant.compute().partition().runScope(), node, material);
      try (var invocation = new PluginInvocationScope(loader)) {
        var operator = factory.create(node, context);
        PassiveOperatorLoader.holdPlugin(operator::close, loader, resources);
        operator.open();
        return new Loaded(node, operator, context);
      }
    }
  }

  private static void require(boolean value) {
    if (!value) throw new IllegalArgumentException("TEMPERATURE_CHAIN_MISMATCH");
  }

  /** 快照只能恢复本计划的关联节点和业务键，禁止调用历史回调补状态。 */
  Map<String, String> restore(PartitionSnapshot base) {
    require(base.at().partition().equals(grant.compute().partition()) && base.cells().size() <= 1);
    if (base.cells().isEmpty()) return Map.of();
    var cell = base.cells().get(0);
    require(cell.store() == PartitionBatch.Store.STATE && cell.node().equals(nodes.get(1).node().nodeId())
        && cell.key().equals(snapshot.ref().groupId()) && cell.slot().value().equals(members.stateName()));
    var values = Map.of(members.stateName(), new String(PartitionUpdate.decode(cell.replacement()), UTF_8));
    new ManagedMapState(members, () -> values).read(0, 1);
    return values;
  }

  @Override public Candidate<Map<String, String>> apply(Map<String, String> previous, Event event) {
    var trigger = event.trigger();
    require(event.kind() == PartitionBatch.Kind.INPUT && trigger.groupId().equals(snapshot.ref().groupId())
        && trigger.sourceInstance().equals(snapshot.stream().ref().sourceInstanceId()));
    var raw = new String(PartitionUpdate.decode(event.source()), UTF_8);
    var readings = new DataStreamJsonCodec().parse(snapshot.stream(), trigger.sourcePartition(), trigger.offset(), raw);
    var state = new HashMap<>(previous);
    var outputs = new ArrayList<PartitionUpdate.Output>();
    var source = (PointInput) nodes.get(0).operator();
    try (var invocation = new PluginInvocationScope(source.getClass().getClassLoader())) {
      for (var reading : readings)
        source.onReading(reading, snapshot, (port, row) -> forward(0, event, port, row, state, outputs));
    }
    require(outputs.size() <= 1);
    var changes = new ArrayList<PartitionBatch.Change>();
    if (!state.equals(previous)) {
      var slot = members.stateName();
      changes.add(new PartitionBatch.Change(PartitionBatch.Store.STATE, nodes.get(1).node().nodeId(),
          trigger.groupId(), new Identity(slot), PartitionUpdate.encode(state.get(slot).getBytes(UTF_8))));
    }
    return new Candidate<>(Map.copyOf(state), new PartitionBatch.Step(event.position(), event.kind(),
        trigger, event.source(), changes, List.of(), List.of(), outputs));
  }

  private void forward(int index, Event event, String port, OutputRecord row, Map<String, String> state,
                       List<PartitionUpdate.Output> outputs) {
    var edge = edges.get(index);
    require(edge.from().portId().value().equals(port));
    var record = new EventRecord(event.trigger().triggerId(), row, Map.of("trigger", event.trigger().triggerId()));
    new EventRecordJsonCodec().requireContract(record, edge.contract());
    var input = new InputEvent(edge.to().portId().value(), record);
    var next = nodes.get(index + 1);
    var key = new TextValue(snapshot.ref().groupId().value());
    require(key.equals(row.payload().field("groupId").value()));
    next.context().enterKeyed(key, row.eventTime(), index == 0 ? state : Map.of());
    try (var invocation = new PluginInvocationScope(next.operator().getClass().getClassLoader())) {
      if (index < 2) {
        next.operator().onEvent(input, (output, value) -> forward(index + 1, event, output, value, state, outputs));
      } else {
        ((ReceiptOutput) next.operator()).onResult(input, intent -> {
          var partition = grant.compute().partition();
          var target = new ResultDelivery.Target(intent.target(), intent.bindingRevision());
          require(intent.result().equals(record) && intent.ruleVersion().equals(partition.version())
              && target.equals(grant.binding().target()));
          var mean = (Float64Value) record.payload().field("mean").value();
          var body = WorkerPreparationCodec.write(new PointUpdate.Mean(key.value(), mean.value())).getBytes(UTF_8);
          var result = new ResultDelivery.Result(partition.spaceId(), partition.runScope(), edge.from().nodeId(),
              event.trigger(), edge.from().portId(), 0);
          var delivery = new ResultDelivery(result, target, PackageDigest.ofBytes(body));
          outputs.add(new PartitionUpdate.Output(delivery, PartitionUpdate.encode(body)));
        });
      }
    } finally {
      next.context().exit();
    }
  }
}
