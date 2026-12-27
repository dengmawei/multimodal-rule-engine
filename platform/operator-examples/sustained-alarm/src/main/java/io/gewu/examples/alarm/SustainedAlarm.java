package io.gewu.examples.alarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.alarm.AlarmPolicy.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.*;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 主路完整判断流进入单键状态机。只有实际开关转换从 out 逐条追加。 */
public final class SustainedAlarm implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final String KIND = "alarm-event";
  private static final Set<String> QUALITY = Set.of("GOOD", "ORIGINAL_VALID", "DERIVED", "UNKNOWN", "BAD");

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      read(config);
      return new ValidationResult(List.of());
    } catch (Invalid invalid) {
      return new ValidationResult(List.of(invalid.diagnostic));
    }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var spec = read(config);
    var fields = new ArrayList<PortContract.FieldRequirement>();
    var conditions = spec.recovery() == null ? List.of(spec.trigger()) : List.of(spec.trigger(), spec.recovery());
    for (String id : conditions) {
      fields.add(new PortContract.FieldRequirement("condition_" + id, STRING, false));
      fields.add(new PortContract.FieldRequirement("reason_" + id, STRING, false));
    }
    if (spec.evidence() == Evidence.INTERVAL) {
      fields.add(new PortContract.FieldRequirement("validUntil", TIMESTAMP, true));
      if (spec.members() == Members.STABLE)
        fields.add(new PortContract.FieldRequirement("membersVersion", STRING, true));
    }
    if (spec.evidence() == Evidence.FINAL_WINDOW) {
      fields.add(new PortContract.FieldRequirement("windowStart", TIMESTAMP, false));
      fields.add(new PortContract.FieldRequirement("windowEnd", TIMESTAMP, false));
      fields.add(new PortContract.FieldRequirement("windowRevision", STRING, false));
      fields.add(new PortContract.FieldRequirement("windowFinal", BOOLEAN, false));
    }

    var modes = spec.evidence() == Evidence.FINAL_WINDOW ? Set.of(APPEND) : Set.of(APPEND, UPSERT);
    return new PortShape(List.of(
        new PortContract("in", PortContract.Direction.INPUT, "input", new PortContract.Cardinality(1, 1),
            new PortContract.EventRequirement(Set.of(spec.kind()), modes, EVENT_TIME, fields, QUALITY, true),
            PortContract.OutputRule.NONE, null),
        new PortContract("out", PortContract.Direction.OUTPUT, "output", new PortContract.Cardinality(1, 32),
            new PortContract.EventRequirement(Set.of(KIND), Set.of(APPEND), EVENT_TIME, List.of(), Set.of("DERIVED"), true),
            PortContract.OutputRule.RESOLVED, null)));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var spec = read(config);
    var ports = describePorts(config);
    var edges = inputs.byPort().getOrDefault("in", List.of());
    require(edges.size() == 1 && inputs.byPort().size() == 1, "in", "必须接入一条完整判断流");
    var input = edges.get(0).contract();
    var key = input.keySemantics();
    var diagnostics = new ArrayList<Diagnostic>();
    try {
      var change = input.changeSemantics();
      var time = input.timeSemantics();
      var wanted = ports.require("in").requirement();
      require(input.recordKinds().equals(wanted.acceptedKinds()) && time.domain() == EVENT_TIME
          && "eventTime".equals(time.field()) && time.quantumNanos() == 1_000_000
          && change.completeChanges() && !change.deletesAllowed() && change.modes().size() == 1
          && wanted.acceptedChanges().containsAll(change.modes()) && QUALITY.containsAll(input.qualityCodes()),
          "in", "需要毫秒事件时间与完整变化，不接受分流、删除、撤回或窗口修订");
      require(spec.members() != Members.SINGLE || !key.kind().equals("group"), "members", "机组不能按单设备计时");
      if (change.modes().contains(UPSERT))
        require(key.kind().equals("group") && change.resultKeyFields().equals(List.of("groupId")),
            "in", "具名判断的修订必须按机组键递增");
      for (var field : wanted.fields()) {
        var source = input.fields().get(field.path());
        var type = source == null ? null : source.type();
        if (field.nullable() && type instanceof ValueType.NullableType nullable) type = nullable.type();
        require(source != null && source.required() && field.type().equals(type),
            "in/" + field.path(), "缺少判断或连续性依据，或字段类型不匹配");
        if (field.path().startsWith("condition_") || field.path().startsWith("reason_")) {
          String meaning = field.path().startsWith("condition_") ? "condition.result" : "condition.reason";
          require(meaning.equals(source.meaning()), "in/" + field.path(), "需要具名判断的三态结果和原因");
        }
      }
    } catch (Invalid invalid) {
      diagnostics.add(invalid.diagnostic);
    }

    String domain = switch (key.kind()) {
      case "group" -> "groups";
      case "device" -> "devices";
      default -> key.kind();
    };
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity(domain), key),
        new NodeRequirements.Time(EVENT_TIME, new Identity("alarm-event-time-ms"), true, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND),
        new Identity("append"), new Identity("default"));
    var binding = context.binding();
    var state = new StateDescriptor(context.nodeId(), "alarmStatus", StateDescriptor.Kind.VALUE, key,
        AlarmStatus.SCHEMA, null, null, new Identity("public-value-json"), new Revision("1"),
        StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(8192, 1));

    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), ports, Map.of("out", output(key, spec)), List.of(state), requirements, Map.of(),
        Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", spec.capability()), diagnostics);
  }

  private static EventContract output(EventContract.KeySemantics key, AlarmPolicy spec) {
    var fields = new TreeMap<String, EventContract.Field>();
    for (String name : List.of("runScope", "definitionId", "definitionVersion", "ruleVersion", "episodeId",
        "eventId", "transition", "condition", "evidenceId", "policy"))
      fields.put(name, new EventContract.Field(STRING, true, null, null));
    for (String name : List.of("conditionSince", "triggeredAt", "effectiveTime", "evidenceTime"))
      fields.put(name, new EventContract.Field(TIMESTAMP, true, null, null));
    if (spec.evidence() == Evidence.FINAL_WINDOW) {
      fields.put("windowStart", new EventContract.Field(TIMESTAMP, true, null, null));
      fields.put("windowEnd", new EventContract.Field(TIMESTAMP, true, null, null));
      fields.put("windowRevision", new EventContract.Field(STRING, true, null, null));
    }
    return new EventContract(new Identity(KIND), Set.of(KIND), fields, key,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), true), Set.of("DERIVED"));
  }

  @Override public AlarmLifecycle create(ResolvedNode node, OperatorContext context) {
    return new AlarmLifecycle(context, read(node.canonicalConfig()), node.stateDescriptors().get(0));
  }
}
