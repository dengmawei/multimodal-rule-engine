package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.PassiveOperatorLoader.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.Command;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import io.gewu.platform.worker.ingress.SharedIngress.Subscription;
import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;

/** 固定命令拥有精确包与类加载器，分区实例只有在原计划、资产及预算复验后才能绑定。 */
public final class EventPackages implements AutoCloseable {
  private final OwnedPreparation resources;
  private final Command command;
  private final ExecutionPlan plan;
  private final Map<Identity, OperatorFactory> factories = new HashMap<>();
  private Operator connector;
  private Operator condition;
  private OperatorExecutionContext context;

  private EventPackages(OwnedPreparation resources, Command command, ExecutionPlan plan) {
    this.resources = resources;
    this.command = command;
    this.plan = plan;
  }

  public Command command() { return command; }
  ResolvedNode node(int index) { return plan.nodes().get(index).resolved(); }
  @Override public void close() throws Exception { resources.close(); }

  static EventPackages load(Path workspace, PackageMaterialClient material, String sdk,
                            Command command, ExecutionPlan plan) throws Exception {
    if (command.selectedStageId() != null || command.recoveryPoint() != null)
      throw new IllegalArgumentException("EVENT_CHAIN_REQUIRED");
    if (MeterPlan.uses(plan)) MeterPlan.verify(plan);
    else if (PowerPlan.uses(plan)) PowerPlan.verify(plan);
    else if (AlarmPlan.uses(plan)) AlarmPlan.verify(plan);
    else if (!plan.equals(EventPlan.window(plan.graphFingerprint(), plan.nodes())))
      throw new IllegalArgumentException("WINDOW_CHAIN_REQUIRED");
    var resources = new OwnedPreparation(Files.createTempDirectory(workspace, "event-run-"));
    var packages = new EventPackages(resources, command, plan);
    try {
      for (var binding : command.bindings()) {
        var path = resources.file(".zip");
        material.fetch(command, binding, sdk, path);
        try (var zip = new ZipFile(path.toFile())) {
          var manifest = manifest(zip);
          // 同一个报告包可同时服务班、日两节点。逐节点核验，分别创建工厂和宿主实例。
          for (var spec : plan.nodes()) {
            var node = spec.resolved();
            if (!node.packageDigest().value().equals(binding.packageDigest())) continue;
            if (!node.operatorType().equals(manifest.operatorType())) throw new IOException("WORKER_PACKAGE_TYPE_MISMATCH");
            var declared = new HashSet<>(manifest.providedCapabilities());
            declared.addAll(manifest.requiredCapabilities());
            if (!declared.containsAll(node.requiredCapabilities())
                || !node.requiredCapabilities().containsAll(manifest.requiredCapabilities()))
              throw new IllegalStateException("WORKER_PACKAGE_CAPABILITY_UNSUPPORTED");
            packages.factories.put(node.nodeId(), factory(zip, manifest.backend(), resources));
          }
        }
      }
      if (packages.factories.size() != plan.nodes().size()) throw new IOException("EVENT_NODE_MISSING");
      var node = packages.node(0);
      var factory = packages.factories.get(node.nodeId());
      var loader = factory.getClass().getClassLoader();
      try (var scope = new PluginInvocationScope(loader)) {
        packages.connector = factory.create(node, new OperatorExecutionContext(new Identity(command.runScope()), node));
        holdPlugin(packages.connector::close, loader, resources);
        packages.connector.open();
      }
      if (AlarmPlan.uses(plan)) {
        var spec = packages.node(1);
        if (!spec.stateDescriptors().isEmpty()) throw new IllegalArgumentException("STATELESS_CONDITION_REQUIRED");
        var evaluator = packages.factories.get(spec.nodeId());
        var plugin = evaluator.getClass().getClassLoader();
        try (var scope = new PluginInvocationScope(plugin)) {
          packages.context = new OperatorExecutionContext(new Identity(command.runScope()), spec);
          packages.condition = evaluator.create(spec, packages.context);
          holdPlugin(packages.condition::close, plugin, resources);
          packages.condition.open();
        }
      }
      return packages;
    } catch (Exception | LinkageError | AssertionError failure) {
      try { resources.close(); }
      catch (Exception cleanup) {
        failure.addSuppressed(cleanup);
        throw new PreparationLedger.Unreleased(resources, failure);
      }
      throw failure;
    }
  }

  /** 保持排队时无需重新调用来源包。按原报、固定解析器和原采样组重建值并与已确认交接中的事件逐字核对。 */
  EventRecord reading(AssetBindingSnapshot assets, Frame frame) {
    var reading = frame.reading();
    var position = reading.report().position();
    var rows = new DataStreamJsonCodec().parse(assets.stream(), position.partition(), position.position(),
        new String(PartitionUpdate.decode(frame.source()), UTF_8));
    var values = rows.stream().map(assets::resolve).flatMap(Optional::stream).toList();
    if (values.size() != 1 || !values.get(0).assetId().equals(frame.subject())
        || !assets.template().unit().equals("℃") || !(values.get(0).reading().value() instanceof Float64Value number))
      throw new IllegalArgumentException("WINDOW_READING_REQUIRED");
    var sample = RuntimeIdentities.sampling(frame.sample(), node(0).requirements().partition().keyDomain(), List.of());
    var at = reading.report().timestampMillis();
    // 源契约仅有六位小数，超精度不得在接管时隐式舍入。
    BigDecimal temperature;
    try { temperature = BigDecimal.valueOf(number.value()).setScale(6); }
    catch (ArithmeticException invalid) { throw new IllegalArgumentException("WINDOW_READING_PRECISION", invalid); }
    var fields = new ObjectValue(Map.of("sampleId", new TextValue(sample.sampleGroupId().value()),
        "value", new DecimalValue(temperature),
        "validUntil", new Int64Value(reading.expiresAtMillis())));
    var output = new OutputRecord("windowReading", new TextValue(frame.subject().value()),
        new TimestampValue(Math.floorDiv(at, 1000), Math.floorMod(at, 1000) * 1_000_000),
        fields, new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    var event = new EventRecord(sample.triggerId(), output, Map.of());
    new EventRecordJsonCodec().requireContract(event, node(0).outputContracts().get("out"));
    return event;
  }

  EventRecord source(AssetBindingSnapshot assets, Frame frame) {
    return connect(reading(assets, frame));
  }

  EventRecord connect(EventRecord record) {
    new EventRecordJsonCodec().requireContract(record, node(0).outputContracts().get("out"));
    String invalid = MeterPlan.uses(plan) ? "METER_SOURCE_INVALID"
        : PowerPlan.uses(plan) ? "POWER_SOURCE_INVALID"
        : AlarmPlan.uses(plan) ? "ALARM_SOURCE_INVALID" : "WINDOW_SOURCE_INVALID";
    var outputs = new ArrayList<OutputRecord>();
    try (var scope = new PluginInvocationScope(connector.getClass().getClassLoader())) {
      connector.onEvent(new InputEvent("connector", record), (port, value) -> {
        if (!"out".equals(port) || !outputs.isEmpty()) throw new IllegalArgumentException(invalid);
        outputs.add(value);
      });
    }
    if (!outputs.equals(List.of(record.value()))) throw new IllegalArgumentException(invalid);
    return record;
  }

  /** 条件包必须逐报给出完整判断，空判断或改写身份、时刻不得延长已有证据。 */
  EventRecord evaluate(EventRecord event, long clock) {
    var outputs = new ArrayList<OutputRecord>();
    context.enter(event, new TimestampValue(Math.floorDiv(clock, 1000),
        Math.floorMod(clock, 1000) * 1_000_000), new HashMap<>());
    try (var scope = new PluginInvocationScope(condition.getClass().getClassLoader())) {
      condition.onEvent(new InputEvent("in", event), (port, value) -> {
        if (!port.equals("out") || !outputs.isEmpty() || !value.entityKey().equals(event.entityKey())
            || !value.eventTime().equals(event.eventTime()) || !value.change().equals(event.change()))
          throw new IllegalArgumentException("ALARM_CONDITION_MISMATCH");
        outputs.add(value);
      });
    } finally {
      context.exit();
    }
    if (outputs.isEmpty()) throw new IllegalArgumentException("ALARM_CONDITION_MISSING");
    var id = EventStateCodec.digest(List.of(node(1).packageDigest(), event.eventId()));
    var record = new EventRecord(new Identity(id.value()), outputs.get(0), Map.of());
    new EventRecordJsonCodec().requireContract(record, node(1).outputContracts().get("out"));
    return record;
  }

  /** 只绑定本命令、已核权订阅和编译分区中的设备。关闭分区宿主后才可释放本次准备持有的包。 */
  public ManagedTimeHost powerHost(OperatorPlanAdmission.Compiled compiled, PowerSource source,
                                   Subscription subscription, RuntimeCommit.Partition partition,
                                   ManagedTimeHost.Limits limits, Set<String> capabilities) {
    var ingress = subscription.ingress();
    if (!PowerPlan.uses(plan) || !plan.equals(compiled.graph())
        || !command.spaceId().equals(compiled.space().value()) || !compiled.space().equals(partition.spaceId())
        || !command.runScope().equals(partition.runScope().value()) || !partition.runScope().equals(ingress.runScope())
        || !partition.version().equals(ingress.version()) || !PowerPlan.SOURCE.equals(ingress.stageId())
        || !PowerPlan.INTEGRAL.equals(partition.stageId())
        || !partition.stageId().equals(subscription.stage()) || !source.stream().equals(subscription.key().stream())
        || subscription.starts().size() != 1
        || !source.branches(plan, subscription.starts().keySet().iterator().next()).equals(subscription.branches()))
      throw new SecurityException("POWER_SUBSCRIPTION_MISMATCH");

    var node = node(1);
    var domain = node.requirements().partition().keyDomain();
    var routes = subscription.branches().stream().filter(branch -> partition.partitionId().equals(
        compiled.partitions().partition(partition.stageId(), new RuntimeCommit.BusinessKey(domain, branch.subject()))))
        .map(branch -> new ManagedTimeHost.Route(branch, ManagedTimeHost.Mode.ORDERED, List.of(node.nodeId()),
            at -> { throw new IllegalStateException("POWER_WINDOW_OWNED_BY_OPERATOR"); })).toList();
    var binding = new ManagedTimeHost.Binding(node, factories.get(node.nodeId()), Map.of(),
        Map.of("in", plan.exchanges().get(0).edge().contract()), frame -> {
          if (frame.reading().timeSource() != RuntimeWindow.TimeSource.SAMPLE)
            throw new IllegalArgumentException("POWER_SAMPLE_TIME_REQUIRED");
          var record = source.capture(frame.sample(), PartitionUpdate.decode(frame.source()));
          return List.of(new InputEvent("in", connect(record)));
        }, action -> RuntimeWindow.Phase.CLOSE_INTERVAL, diagnostic -> {
          throw new IllegalStateException("POWER_OPERATOR_DIAGNOSTIC");
        });
    return new ManagedTimeHost(partition, limits, capabilities, List.of(binding), routes);
  }

  ManagedTimeHost.Binding meter(int index, AssetBindingSnapshot assets, MeterInbox inbox) {
    var node = node(index);
    if (!MeterPlan.uses(plan) || (index == 1) != (inbox == null)) throw new SecurityException("METER_CHAIN_REQUIRED");
    return new ManagedTimeHost.Binding(node, factories.get(node.nodeId()), plan.nodes().get(index).resourceSnapshots(),
        Map.of("in", plan.exchanges().get(index - 1).edge().contract()),
        inbox == null ? frame -> List.of(new InputEvent("in", meterReading(assets, frame))) : inbox,
        action -> RuntimeWindow.Phase.CLOSE_INTERVAL, diagnostic -> {
          throw new IllegalStateException("METER_OPERATOR_DIAGNOSTIC");
        });
  }

  EventRecord meterReading(AssetBindingSnapshot assets, Frame frame) {
    var position = frame.reading().report().position();
    var packet = new DataStreamJsonCodec().parse(assets.stream(), position.partition(), position.position(),
        new String(PartitionUpdate.decode(frame.source()), UTF_8));
    var record = MeterSource.capture(assets, packet);
    if (!record.entityKey().equals(new TextValue(frame.subject().value())))
      throw new SecurityException("METER_SOURCE_MISMATCH");
    return record;
  }

  ManagedTimeHost.Binding binding(int index, AssetBindingSnapshot assets) {
    var node = node(index);
    return new ManagedTimeHost.Binding(node, factories.get(node.nodeId()), plan.nodes().get(index).resourceSnapshots(),
        Map.of("in", plan.exchanges().get(index - 1).edge().contract()),
        frame -> {
          if (AlarmPlan.uses(plan)) throw new SecurityException("ALARM_TRANSFER_REQUIRED");
          return List.of(new InputEvent("in", reading(assets, frame)));
        },
        action -> RuntimeWindow.Phase.CLOSE_INTERVAL, diagnostic -> {
          throw new IllegalStateException("EVENT_OPERATOR_DIAGNOSTIC");
        });
  }
}
