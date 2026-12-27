package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.json.PlanningContractChecks;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.SamplingChecks;
import java.util.*;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.SAMPLING_GROUP_V1;

/**
 * 已获准节点的一轮同步回调。调用方持有精确包、已打开的实例及当前业务键的已提交快照，
 * 负责归组、重读判定和最终提交。失败时整轮候选作废，不调用单事件入口。
 */
final class SamplingGroupRunner {
  record Emission(String portId, OutputRecord value) {}
  record Snapshot(Identity run, Identity nodeId, PackageDigest digest, Identity subject,
      Map<String, String> values) {
    Snapshot {
      Objects.requireNonNull(run);
      Objects.requireNonNull(nodeId);
      Objects.requireNonNull(digest);
      Objects.requireNonNull(subject);
      values = Map.copyOf(values);
    }
  }
  record Candidate(Identity groupId, Snapshot state, List<Emission> outputs) {
    Candidate { outputs = List.copyOf(outputs); }
  }

  private final ResolvedNode node;
  private final OperatorExecutionContext context;
  private final SamplingGroupOperator operator;
  private final Map<String, EventContract> inputs;
  private final Map<String, StateDescriptor> states = new HashMap<>();
  private final EventRecordJsonCodec records = new EventRecordJsonCodec();

  SamplingGroupRunner(Manifest manifest, ResolvedNode node, OperatorExecutionContext context, Operator operator,
      Map<String, EventContract> inputs) {
    var mismatch = SamplingChecks.nodeMismatch(manifest, node, Set.of(SAMPLING_GROUP_V1,
        "PORT_DISCOVERY_V1", "KEYED_STATE_V1", ManifestCapabilityRegistry.MANAGED_VALUE_STATE_V1,
        ManifestCapabilityRegistry.BOUNDED_MAP_STATE_V1));
    if (mismatch != null) throw new IllegalArgumentException(mismatch);
    var ports = SamplingChecks.portMismatch(node.nodeId(), node.portShape());
    if (ports != null) throw new IllegalArgumentException(ports);
    if (!node.requiredCapabilities().contains(SAMPLING_GROUP_V1)
        || !(operator instanceof SamplingGroupOperator grouped))
      throw new IllegalArgumentException("SAMPLING_CALLBACK_REQUIRED");
    if (!manifest.operatorType().equals(node.operatorType()) || !node.nodeId().equals(context.nodeId())
        || !node.packageDigest().equals(context.packageDigest()))
      throw new IllegalArgumentException("SAMPLING_NODE_MISMATCH");
    this.node = node;
    this.context = context;
    this.operator = grouped;
    this.inputs = Map.copyOf(inputs);
    node.stateDescriptors().forEach(state -> states.put(state.stateName(), state));
    for (var port : node.portShape().ports()) {
      if (port.direction() == PortContract.Direction.INPUT && port.connections().min() > 0
          && !this.inputs.containsKey(port.portId()))
        throw new IllegalArgumentException("SAMPLING_INPUT_MISSING");
    }
    this.inputs.forEach((id, contract) -> {
      var port = node.portShape().require(id);
      if (port.direction() != PortContract.Direction.INPUT
          || PlanningContractChecks.compare(port.requirement(), contract) != null)
        throw new IllegalArgumentException("SAMPLING_INPUT_MISMATCH");
    });
  }

  Candidate invoke(SamplingEvent sampling, List<InputEvent> inputsForGroup, PublicValue.TimestampValue clock,
      Optional<Snapshot> committed) {
    return invoke(sampling, inputsForGroup, clock, committed, null);
  }

  /** 只在宿主已核实冻结成员关系的换键边上允许保留原事件实体。 */
  Candidate invoke(SamplingEvent sampling, List<InputEvent> inputsForGroup, PublicValue.TimestampValue clock,
      Optional<Snapshot> committed, Identity member) {
    var group = new SamplingGroup(node.nodeId(), SamplingEventJsonCodec.sampleGroupId(sampling),
        sampling, inputsForGroup);
    for (var input : group.inputs()) {
      var contract = inputs.get(input.inputPortId());
      if (contract == null) throw new IllegalArgumentException("SAMPLING_INPUT_MISMATCH");
      records.requireContract(input.event(), contract);
      if (!input.event().entityKey().equals(group.businessKey())
          && !(member != null && input.event().entityKey().equals(new PublicValue.TextValue(member.value())))
          && !input.event().entityKey().equals(new PublicValue.TextValue(sampling.rule().device().deviceId().value())))
        throw new IllegalArgumentException("SAMPLING_ENTITY_MISMATCH");
      var time = java.time.Instant.ofEpochMilli(sampling.reports().get(0).timestampMillis());
      if (!input.event().eventTime().instant().equals(time))
        throw new IllegalArgumentException("SAMPLING_TIME_MISMATCH");
    }

    return evaluate(group, clock, committed);
  }

  /** 来源没有画布入边，由输入包依据已冻结的设备、流、角色和原位置复核连接器交接。 */
  Candidate source(SamplingEvent sampling, List<InputEvent> readings, PublicValue.TimestampValue clock,
      Optional<Snapshot> committed) {
    if (!inputs.isEmpty() || !"asset.input".equals(node.operatorType()))
      throw new IllegalArgumentException("SAMPLING_SOURCE_MISMATCH");
    return evaluate(new SamplingGroup(node.nodeId(), SamplingEventJsonCodec.sampleGroupId(sampling),
        sampling, readings), clock, committed);
  }

  /** 恢复和计算共用完整检查，未读的状态也不能跨键、跨包或超限。 */
  void validate(Snapshot snapshot, Identity subject) {
    if (!snapshot.run().equals(context.runScope()) || !snapshot.nodeId().equals(node.nodeId())
        || !snapshot.digest().equals(node.packageDigest()) || !snapshot.subject().equals(subject))
      throw new IllegalArgumentException("SAMPLING_SNAPSHOT_MISMATCH");
    snapshot.values().forEach((name, value) -> {
      var state = states.get(name);
      if (state == null) throw new IllegalArgumentException("WORKER_STATE_UNDECLARED");
      if (state.kind() == StateDescriptor.Kind.VALUE) SampleState.decode(state, value);
      else new ManagedMapState(state, snapshot::values).read(0, 1);
    });
  }

  private Candidate evaluate(SamplingGroup group, PublicValue.TimestampValue clock, Optional<Snapshot> committed) {
    var subject = group.sampling().rule().subjectId();
    var working = new HashMap<String, String>();
    committed.ifPresent(snapshot -> {
      validate(snapshot, subject);
      working.putAll(snapshot.values());
    });
    var outputs = new ArrayList<Emission>();
    context.enterKeyed(group.businessKey(), clock, working);
    try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
      var callback = context.current();
      operator.onSamplingGroup(group, (port, output) -> {
        if (context.current() != callback) throw new IllegalStateException("WORKER_CALLBACK_EXPIRED");
        var contract = node.outputContracts().get(port);
        if (contract == null) throw new IllegalArgumentException("SAMPLING_OUTPUT_MISMATCH");
        // 校验候选值时仅借用组标识，正式结果身份由后续提交分配。
        records.requireContract(new EventRecord(group.groupId(), output, Map.of()), contract);
        outputs.add(new Emission(port, output));
      });
      var next = new Snapshot(context.runScope(), node.nodeId(), node.packageDigest(), subject, working);
      return new Candidate(group.groupId(), next, outputs);
    } finally {
      context.exit();
    }
  }
}
