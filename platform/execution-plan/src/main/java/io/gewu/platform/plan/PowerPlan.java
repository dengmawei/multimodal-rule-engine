package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.NodeRequirements;
import java.util.*;

/** 同设备功率到积分终值的独立计划。只向前转交原报，不接表底、班日汇总或换键边。 */
public final class PowerPlan {
  private PowerPlan() {}

  public static final Identity RULE = new Identity("managed-power-integral-v1");
  public static final Identity SOURCE = new Identity("source");
  public static final Identity INTEGRAL = new Identity("integral");
  private static final Identity OUT = new Identity("out"), IN = new Identity("in");
  private static final Identity EDGE = new Identity("integral.in");
  public static final List<String> IDS = List.of(SOURCE.value(), INTEGRAL.value());

  public static boolean uses(ExecutionPlan plan) { return RULE.equals(plan.rules()); }

  public static ExecutionPlan power(PackageDigest graphFingerprint, List<NodeSpec> nodes) {
    return power(graphFingerprint, nodes, null);
  }

  public static HttpReceipt receipt(ExecutionPlan plan) {
    if (!uses(plan) || plan.terminals().size() != 1)
      throw new IllegalArgumentException("POWER_TERMINAL_REQUIRED");
    return plan.terminals().get(0).receipt();
  }

  public static ExecutionPlan power(PackageDigest graphFingerprint, List<NodeSpec> nodes, HttpReceipt receipt) {
    if (nodes.size() != 2) throw new IllegalArgumentException("POWER_CHAIN_REQUIRED");
    var source = nodes.get(0);
    var integral = nodes.get(1);
    var connector = source.connector();
    var first = source.resolved();
    var last = integral.resolved();
    var demands = last.requirements();
    var config = last.canonicalConfig().value().values();
    if (!SOURCE.equals(first.nodeId()) || !INTEGRAL.equals(last.nodeId())
        || !first.operatorType().equals("gewu.industrial.power-reading")
        || !last.operatorType().equals("gewu.industrial.power-integral")
        || source.role() != Role.SOURCE || integral.role() != Role.OPERATOR
        || connector == null || !PowerSource.supports(connector) || integral.connector() != null
        || !source.resourceSnapshots().isEmpty() || !integral.resourceSnapshots().isEmpty()
        || !first.canonicalConfig().value().values().isEmpty() || !first.stateDescriptors().isEmpty()
        || !first.requirements().equals(demands) || !demands.orderingProfile().equals(new Identity("ordered"))
        || !demands.partition().equals(new NodeRequirements.Partition(new Identity("devices"),
            IntervalCoverageContract.contract().keySemantics()))
        || !demands.time().profile().equals(NodeRequirements.Time.POINT_EVENT_TIME_MS_V1)
        || !new TextValue("power").equals(config.get("field")) || !new TextValue("IMPORT").equals(config.get("direction"))
        || !last.requiredCapabilities().contains("MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE"))
      throw new IllegalArgumentException("POWER_CHAIN_REQUIRED");

    var reading = first.outputContracts().get("out");
    var result = last.outputContracts().get("out");
    if (reading == null || !reading.recordKinds().equals(Set.of("instantReading"))
        || result == null || !result.recordKinds().equals(Set.of("powerIntegral")))
      throw new IllegalArgumentException("POWER_CONTRACT_REQUIRED");

    // 正式分钟图必须来自原修订中的显式参数，不能把半小时默认值或另一个入口的寿命改写成分钟配置。
    if (!(config.get("periodMillis") instanceof DecimalValue period) || period.value().longValueExact() != 60000
        || !(config.get("offsetMillis") instanceof DecimalValue offset) || offset.value().signum() != 0
        || !(config.get("validForMillis") instanceof DecimalValue ttl)
        || ttl.value().longValueExact() <= 0 || ttl.value().longValueExact() > 86400000)
      throw new IllegalArgumentException("POWER_MINUTE_REQUIRED");

    var from = new PortRef(SOURCE, OUT);
    var to = new PortRef(INTEGRAL, IN);
    var stages = List.of(
        new StageSpec(SOURCE, List.of(SOURCE), Role.SOURCE, first.requirements(), List.of(),
            List.of(new PortMapping(OUT, from, EDGE)), List.of()),
        new StageSpec(INTEGRAL, List.of(INTEGRAL), Role.OPERATOR, demands,
            List.of(new PortMapping(IN, to, EDGE)), List.of(), List.of()));
    var exchange = new ExchangeSpec(EDGE, new EdgeSpec(EDGE, from, to, reading), SOURCE, INTEGRAL, OUT, IN,
        Mode.FORWARD, demands.partition(), demands.orderingProfile());
    var terminal = new TerminalSpec(new PortRef(INTEGRAL, OUT),
        receipt == null ? TerminalMode.DISCARD_AUDITED : TerminalMode.HTTP_RECEIPT, receipt);
    var basis = PlanningFingerprint.of("power-inputs-v1", nodes.stream().map(spec ->
        List.of(spec.resolved(), spec.catalogGeneration(), spec.validationAttempt(),
            spec.resourceContextFingerprint())).toList());
    var fingerprint = PlanningFingerprint.of(RULE.value(),
        List.of(graphFingerprint, basis, connector.profile(), connector.descriptorDigest()));
    // 审计计划沿用原指纹。可交付计划额外冻结目标版本和目录内容，任一变化都要重新签发。
    if (receipt != null) fingerprint = PlanningFingerprint.of("power-http-receipt-v1",
        List.of(fingerprint, receipt.targetId(), receipt.bindingRevision(), receipt.resourceDigest()));
    return new ExecutionPlan(RULE, graphFingerprint, basis, fingerprint, nodes, stages, List.of(exchange), List.of(terminal));
  }

  public static void verify(ExecutionPlan plan) {
    if (!power(plan.graphFingerprint(), plan.nodes(), receipt(plan)).equals(plan))
      throw new IllegalArgumentException("POWER_PLAN_MISMATCH");
  }

  /** 以已核权的完整成员和两阶段回执编译。每台泵独立等待本设备的上游证明，读数到达不代表进度。 */
  public static Compiled compile(ExecutionPlan plan, PowerSource source, Map<Identity, Proof> proofs,
                                 Target target, SamplingAdmission.Capacity capacity) {
    verify(plan);
    if (!source.connector().equals(plan.nodes().get(0).connector()))
      throw new IllegalArgumentException("POWER_SOURCE_MISMATCH");
    if (!target.progress().equals(Map.of(INTEGRAL, RuntimeWindow.ProgressSource.VERIFIED_MARKER))
        || !target.reliableCutoff().isEmpty())
      throw new IllegalArgumentException("TRUSTED_PROGRESS_REQUIRED");

    var budget = new PartitionPlanner.Budget(capacity.partitionBytes(), capacity.partitionTimers(),
        target.capabilities().stream().sorted().map(Identity::new).toList());
    var snapshot = source.snapshot();
    var members = snapshot.content().members().keySet().stream().sorted(Comparator.comparing(Identity::value))
        .map(key -> new PartitionPlanner.Member(key, capacity.memberBytes(), capacity.memberTimers(), null)).toList();
    var stages = plan.nodes().stream().map(spec -> {
      var node = spec.resolved();
      return new PartitionPlanner.Stage(node.nodeId(), node.requirements().partition(),
          node.requirements().orderingProfile(), node.requiredCapabilities().stream().sorted().map(Identity::new).toList(),
          Collections.nCopies(capacity.partitions(), budget), null, members);
    }).toList();
    var request = new PartitionPlanner.Request(plan.planFingerprint(), PartitionPlanner.Preference.BALANCED,
        capacity.computeConcurrency(), capacity.commitConcurrency(), stages,
        List.of(new PartitionPlanner.Exchange(EDGE, SOURCE, INTEGRAL, null, List.of())));
    var ref = snapshot.ref();
    var assets = new Assets(new AssetResourceRef.ReadScope(ref.spaceId(), Set.of()), Map.of(),
        Map.of(ref.contentDigest(), snapshot));
    return OperatorPlanAdmission.compile(plan, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }
}
