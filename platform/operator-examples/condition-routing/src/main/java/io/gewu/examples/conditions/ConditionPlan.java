package io.gewu.examples.conditions;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.*;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;

/** 只转交当前记录。状态、定时与故障重放由持有完整输入和提交位置的宿主管理。 */
abstract class ConditionPlan implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final Set<String> CAPABILITIES = Set.of("PORT_DISCOVERY_V1", ManifestCapabilityRegistry.STAGE_EXCHANGE_TIME_V1);
  static final Set<String> QUALITY = Set.of("GOOD", "ORIGINAL_VALID", "DERIVED", "UNKNOWN", "BAD");
  static final String RESULT = "condition_";
  static final String REASON = "reason_";

  static final class Invalid extends IllegalArgumentException {
    final Diagnostic error;

    Invalid(String path, String message) {
      super(message);
      error = new Diagnostic("CONDITION_INVALID", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
          new Diagnostic.Location(null, path, null), message, null, false, null);
    }
  }

  static void check(boolean valid, String path, String message) {
    if (!valid) throw new Invalid(path, message);
  }

  static String text(ObjectValue row, String key, String path) {
    var value = row.values().get(key);
    if (value instanceof TextValue s && !s.value().isBlank() && s.value().length() <= 128
        && s.value().chars().noneMatch(Character::isISOControl)) return s.value();
    throw new Invalid(path + "/" + key, "需要非空短文本");
  }

  static String id(ObjectValue row, String key, String path) {
    var name = text(row, key, path);
    check(name.matches("[A-Za-z][A-Za-z0-9_]{0,63}"), path + "/" + key, "标识须以字母开头并只包含字母、数字和下划线");
    return name;
  }

  static void keys(ObjectValue row, String path, String... allowed) {
    check(Set.of(allowed).containsAll(row.values().keySet()), path, "存在未声明的配置项");
  }

  static EventContract.Field stringField(String meaning) {
    return new EventContract.Field(STRING, true, null, meaning);
  }

  static PortContract port(String name, String kind, List<PortContract.FieldRequirement> fields,
      Set<EventContract.ChangeMode> modes, boolean complete) {
    boolean input = name.equals("in");
    return new PortContract(name, input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT,
        input ? "input" : "output", input ? new PortContract.Cardinality(1, 1)
            : new PortContract.Cardinality(name.equals("out") ? 1 : 0, 32),
        new PortContract.EventRequirement(Set.of(kind), modes, EVENT_TIME, fields, QUALITY, complete),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  static String kind(ObjectValue config) {
    String kind = text(config, "kind", "");
    check(kind.matches("[a-zA-Z0-9][a-zA-Z0-9_.:-]*"), "/kind", "记录类型无效");
    return kind;
  }

  @Override public final ValidationResult validateConfig(ConfigView config) {
    try {
      describePorts(config);
      return new ValidationResult(List.of());
    } catch (Invalid invalid) {
      return new ValidationResult(List.of(invalid.error));
    }
  }

  abstract EventContract output(ObjectValue config, EventContract input);

  @Override public final ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var ports = describePorts(config);
    var edges = inputs.byPort().getOrDefault("in", List.of());
    check(edges.size() == 1 && inputs.byPort().size() == 1, "/in", "只接受一个输入");
    var input = edges.get(0).contract();
    var time = input.timeSemantics();
    var change = input.changeSemantics();
    boolean updates = change.modes().equals(Set.of(UPSERT));
    var diagnostics = new ArrayList<Diagnostic>();
    EventContract output;
    try {
      check(input.recordKindFields() == null && input.recordKinds().equals(Set.of(kind(config.value())))
          && time.domain() == EVENT_TIME && "eventTime".equals(time.field()) && time.quantumNanos() == 1_000_000,
          "/in", "需要单一记录类型与毫秒事件时间");
      check(change.modes().equals(Set.of(APPEND)) || updates && change.completeChanges() && !change.deletesAllowed(),
          "/in", "只接受追加或完整的非删除修订");
      if (updates) {
        check(change.resultKeyFields().equals(List.of("groupId")) && input.keySemantics().kind().equals("group")
            && required(input, "groupId", STRING) && required(input, "effectiveTime", ValueType.Primitive.TIMESTAMP),
            "/in", "当前阶段时间协议只支持以 groupId 修订且含 effectiveTime 的机组输入");
      }
      for (var field : ports.require("in").requirement().fields()) {
        var source = input.fields().get(field.path());
        var type = source == null ? null : source.type();
        if (type instanceof ValueType.NullableType nullable && field.nullable()) type = nullable.type();
        check(source != null && source.required() && field.type().equals(type)
            && Objects.equals(source.unit(), field.unit()), "/in/" + field.path(), "字段不存在或类型、单位不符");
      }
      output = output(config.value(), input);
    } catch (Invalid invalid) {
      diagnostics.add(invalid.error);
      // 让宿主在节点诊断中保留连线位置。带 ERROR 的候选不能进入执行计划。
      output = new EventContract(new Identity("rejected"), input.recordKinds(), input.fields(), input.keySemantics(),
          time, new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), false), input.qualityCodes());
    }

    var outputs = new TreeMap<String, EventContract>();
    for (var port : ports.ports()) {
      if (port.direction() == PortContract.Direction.OUTPUT) outputs.put(port.portId(), output);
    }
    var key = input.keySemantics();
    var domain = switch (key.kind()) {
      case "group" -> "groups";
      case "device" -> "devices";
      default -> key.kind();
    };
    var modes = output.changeSemantics().modes();
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity(domain), key),
        new NodeRequirements.Time(EVENT_TIME, NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1, updates, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, modes,
        new Identity(modes.contains(UPSERT) ? "complete-upsert" : "append"), new Identity("default"));
    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), ports, outputs, List.of(), requirements, Map.of(), CAPABILITIES, diagnostics);
  }

  private static boolean required(EventContract input, String field, ValueType type) {
    var source = input.fields().get(field);
    return source != null && source.required() && type.equals(source.type());
  }

  @FunctionalInterface
  interface Callback extends Operator {
    default void open() {}
    default void close() {}
  }
}
