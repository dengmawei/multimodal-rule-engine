package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.sdk.ManagedCallbacks.Observation;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.time.Instant;
import java.util.*;

/** 一个逻辑分区每节点一个实例。只把 SDK 上下文交给包，输入解码和窗口规则归冻结计划所有。 */
final class ManagedNode implements ManagedCallbacks.Host, AutoCloseable {
  private final Binding binding;
  private final ManagedCallbacks callbacks;
  private final EventRecordJsonCodec records = new EventRecordJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  final ManagedProfile profile;
  private Operator operator;
  private Route active;

  ManagedNode(Partition partition, Binding binding, Set<String> available) {
    this.binding = binding;
    var node = binding.node();
    if (binding.decode() instanceof DerivedInbox inbox) inbox.requireConsumer(partition, node);
    if (binding.decode() instanceof MeterInbox inbox) inbox.requireConsumer(partition, node);
    profile = ManagedProfile.require(node, available);
    callbacks = new ManagedCallbacks(partition, node, available, binding.resources(), this);

    binding.inputs().forEach((id, contract) -> {
      var port = node.portShape().require(id);
      if (port.direction() != PortContract.Direction.INPUT
          || PlanningContractChecks.compare(port.requirement(), contract) != null)
        throw new IllegalArgumentException("MANAGED_INPUT_CONTRACT");
    });
    for (var port : node.portShape().ports()) {
      if (port.direction() == PortContract.Direction.INPUT && port.connections().min() > 0
          && !binding.inputs().containsKey(port.portId()))
        throw new IllegalArgumentException("MANAGED_INPUT_MISSING");
    }
  }

  void open() {
    var factory = binding.factory();
    try (var scope = new PluginInvocationScope(factory.getClass().getClassLoader())) {
      operator = Objects.requireNonNull(factory.create(binding.node(), callbacks.context()));
      if (!(operator instanceof TimerAwareV2) || operator instanceof TimerAware
          || (operator instanceof SamplingGroupOperator) != (profile.entry() == ManagedProfile.Entry.SAMPLING_GROUP))
        throw new IllegalArgumentException("MANAGED_ENTRY_MISMATCH");

      operator.open();
    }
  }

  ManagedFrame empty(Identity subject) {
    return callbacks.empty(new BusinessKey(binding.node().requirements().partition().keyDomain(), subject));
  }

  RuntimeWindow.Phase phase(Action action) {
    var phase = Objects.requireNonNull(binding.phase().apply(action));
    if (phase == RuntimeWindow.Phase.UPDATE) throw new IllegalArgumentException("MANAGED_TIMER_PHASE");
    return phase;
  }

  /** trigger 只标识本次触发。提交适配器按节点、端口和输出序号再分配结果身份。 */
  ManagedFrame invoke(Route route, ManagedFrame previous, Observation time, Identity trigger,
                      Frame data, SamplingEvent sample, Action action, List<Emission> outputs, int maximum) {
    var node = binding.node();
    OutputCollector collect = collector(previous, trigger, outputs, maximum);

    active = route;
    try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
      if (action != null)
        return callbacks.onTimer(previous, time, (TimerAwareV2) operator, action, collect);

      return accept(previous, time, data, sample, node, collect);
    } finally {
      active = null;
    }
  }

  ManagedFrame transfer(Route route, ManagedFrame previous, Observation time, AlarmBatch.Item item,
                        List<Emission> outputs, int maximum) {
    active = route;
    try {
      return transfer(previous, time, item.transfer(), new InputEvent("in", item.event()), outputs, maximum);
    } finally {
      active = null;
    }
  }

  /** 仅由已确认、经分区表复验的换键交接调用。保留事件成员身份，状态使用目的业务键。 */
  ManagedFrame transfer(ManagedFrame previous, Observation time, Transfer proof, InputEvent input,
                        List<Emission> outputs, int maximum) {
    var contract = binding.inputs().get(input.inputPortId());
    if (contract == null || !proof.route().destinationKey().equals(previous.owner().key())
        || !proof.route().destinationStage().equals(previous.owner().stageId())
        || !new PublicValue.TextValue(proof.originalKey().value().value()).equals(input.event().entityKey()))
      throw new IllegalArgumentException("MANAGED_TRANSFER_MISMATCH");
    records.requireContract(input.event(), contract);
    try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
      return callbacks.onEvent(previous, time, operator, input,
          collector(previous, proof.triggerId(), outputs, maximum));
    }
  }

  private OutputCollector collector(ManagedFrame previous, Identity trigger, List<Emission> outputs, int maximum) {
    var node = binding.node();
    return (port, value) -> {
      if (outputs.size() >= maximum) throw new IllegalStateException("MANAGED_OUTPUT_LIMIT");
      var contract = node.outputContracts().get(port);
      if (contract == null) throw new IllegalArgumentException("MANAGED_OUTPUT_CONTRACT");
      records.requireContract(new EventRecord(trigger, value, Map.of()), contract);
      outputs.add(new Emission(previous.owner(), trigger, port, value));
    };
  }

  private ManagedFrame accept(ManagedFrame previous, Observation time, Frame data, SamplingEvent sample,
                              ResolvedNode node, OutputCollector collect) {
    var report = sample.reports().get(0);
    var inputs = List.copyOf(binding.decode().apply(data));
    for (var input : inputs) {
      // 保留来源字段只由已确认派生边生成，普通事件或外部解码器不能自报生产者。
      var trace = input.event().trace();
      if (!(binding.decode() instanceof DerivedInbox) && !(binding.decode() instanceof MeterInbox)
          && (trace.containsKey("sourceNodeId") || trace.containsKey("sourcePortId")))
        throw new IllegalArgumentException("MANAGED_UNTRUSTED_SOURCE");
      var contract = binding.inputs().get(input.inputPortId());
      var key = input.event().entityKey();
      if (contract == null || !Instant.ofEpochMilli(report.timestampMillis()).equals(input.event().eventTime().instant())
          || !key.equals(new PublicValue.TextValue(data.subject().value()))
              && !key.equals(new PublicValue.TextValue(report.deviceId().value())))
        throw new IllegalArgumentException("MANAGED_INPUT_MISMATCH");
      records.requireContract(input.event(), contract);
    }

    if (operator instanceof SamplingGroupOperator grouped) {
      var group = new SamplingGroup(node.nodeId(), SamplingEventJsonCodec.sampleGroupId(sample), sample, inputs);
      return callbacks.onSamplingGroup(previous, time, grouped, group, collect);
    }
    if (inputs.size() != 1) throw new IllegalArgumentException("MANAGED_SINGLE_INPUT_REQUIRED");
    return callbacks.onEvent(previous, time, operator, inputs.get(0), collect);
  }

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    var text = schema == null ? values.encodeTagged(value) : values.encodeCanonical(value, schema);
    return text.getBytes(UTF_8).length;
  }

  @Override public RuntimeWindow windowFor(long millis, Identity branch) {
    var plan = active.branch();
    if (!plan.branchId().equals(branch)) throw new IllegalArgumentException("MANAGED_WINDOW_BRANCH");
    var window = active.windows().apply(millis);
    if (window.policy() != plan.policy() || window.progressSource() != plan.progress())
      throw new IllegalArgumentException("MANAGED_WINDOW_POLICY");
    return window;
  }

  @Override public void diagnose(Diagnostic diagnostic) { binding.diagnose().accept(diagnostic); }

  @Override public void close() {
    if (operator == null) return;
    try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
      operator.close();
      operator = null;
    }
  }
}
