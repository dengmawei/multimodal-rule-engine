package io.gewu.examples.alarmmapping;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 单一已冻结的机组告警来源。映射包只转换事件，不持有告警状态、计数或去重进度。 */
public final class AlarmEventMapping implements OperatorPlanner, PortDescriber, OperatorFactory {
  public static final ManagedProfile PROFILE = new ManagedProfile(ManagedProfile.Entry.EVENT,
      ManagedProfile.Clocks.EVENT_TIME, Set.of());
  static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", PROFILE.capability());
  static final Identity GROUPS = new Identity("groups");
  static final EventContract.KeySemantics GROUP =
      new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key"));
  static final EventContract ALARM = contract(false);
  static final EventContract EVENT = contract(true);
  static final List<String> DEFINITION = List.of("definitionId", "definitionVersion", "ruleVersion", "policy");

  // 只接受当前持续告警的非窗口契约。所有原始告警字段保留供下游核对，唯一标识不重编。
  private static EventContract contract(boolean mapped) {
    var fields = new TreeMap<String, EventContract.Field>();
    for (var name : List.of("runScope", "definitionId", "definitionVersion", "ruleVersion", "episodeId",
        "eventId", "transition", "condition", "evidenceId", "policy"))
      fields.put(name, new EventContract.Field(STRING, true, null, null));
    for (var name : List.of("conditionSince", "triggeredAt", "effectiveTime", "evidenceTime"))
      fields.put(name, new EventContract.Field(TIMESTAMP, true, null, null));
    if (mapped) {
      for (var name : List.of("groupId", "producerId", "scopeId"))
        fields.put(name, new EventContract.Field(STRING, true, null, null));
      fields.put("objectId", new EventContract.Field(new ValueType.NullableType(STRING), true, null, null));
    }
    String kind = mapped ? "business-event" : "alarm-event";
    return new EventContract(new Identity(kind), Set.of(kind), fields, GROUP,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), true), Set.of("DERIVED"));
  }

  private static Diagnostic error(String path, String message) {
    return new Diagnostic("ALARM_MAPPING_INVALID", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(null, path, null), message, null, false, null);
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    var fields = config.value().values();
    var errors = new ArrayList<Diagnostic>();
    for (var key : List.of("sourceNodeId", "definitionId", "definitionVersion", "ruleVersion")) {
      if (!(fields.get(key) instanceof TextValue text) || !text.value().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))
        errors.add(error("/" + key, "缺少冻结来源或版本标识，或格式无效"));
    }
    if (!new TextValue("STRICT").equals(fields.get("policy")))
      errors.add(error("/policy", "只接受按可信进度结算的告警"));
    if (fields.keySet().stream().anyMatch(k -> !k.equals("sourceNodeId") && !DEFINITION.contains(k)))
      errors.add(error("", "不允许额外配置或覆盖宿主运行范围"));
    return new ValidationResult(errors);
  }

  private static PortContract port(boolean input, EventContract contract) {
    var fields = new ArrayList<FieldRequirement>();
    if (input) contract.fields().forEach((name, field) -> fields.add(new FieldRequirement(name, field.type(), false)));
    return new PortContract(input ? "in" : "out", input ? Direction.INPUT : Direction.OUTPUT,
        input ? "input" : "output", new Cardinality(1, input ? 1 : 32),
        new EventRequirement(contract.recordKinds(), Set.of(APPEND), EVENT_TIME, fields, contract.qualityCodes(), true),
        input ? OutputRule.NONE : OutputRule.RESOLVED, null);
  }

  @Override public PortShape describePorts(ConfigView config) {
    return new PortShape(List.of(port(true, ALARM), port(false, EVENT)));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var errors = new ArrayList<>(validateConfig(config).diagnostics());
    var edges = inputs.byPort().getOrDefault("in", List.of());
    if (inputs.byPort().size() != 1 || edges.size() != 1) {
      errors.add(error("/in", "只接受一条告警来源边"));
    } else {
      var edge = edges.get(0);
      if (!new TextValue(edge.upstreamNodeId().value()).equals(config.value().values().get("sourceNodeId"))
          || !"out".equals(edge.upstreamPortId()) || edge.upstreamNodeId().equals(context.nodeId()))
        errors.add(error("/sourceNodeId", "实际连线必须来自指定告警节点的 out"));
      if (!ALARM.equals(edge.contract()))
        errors.add(error("/in", "要求完整的毫秒机组告警追加契约"));
    }

    var binding = context.binding();
    var requirements = new NodeRequirements(new NodeRequirements.Partition(GROUPS, GROUP),
        new NodeRequirements.Time(EVENT_TIME, new Identity("alarm-event-time-ms"), true, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND),
        new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of("out", EVENT), List.of(),
        requirements, Map.of(), CAPS, errors);
  }

  @Override public AlarmEventMapper create(ResolvedNode node, OperatorContext context) {
    if (!node.diagnostics().isEmpty() || !validateConfig(node.canonicalConfig()).valid()
        || !node.requiredCapabilities().equals(CAPS) || !node.stateDescriptors().isEmpty()
        || !node.outputContracts().equals(Map.of("out", EVENT))
        || !context.nodeId().equals(node.nodeId()) || !context.packageDigest().equals(node.packageDigest())
        || !context.config().equals(node.canonicalConfig()))
      throw new IllegalArgumentException("ALARM_MAPPING_PLAN_MISMATCH");
    return new AlarmEventMapper(context);
  }
}
