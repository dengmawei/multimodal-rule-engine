package io.gewu.examples.periodaggregate;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 一分钟点样本按设备键计算。输入单位和精度属于端口契约。 */
public final class PeriodAggregatePlanner implements OperatorPlanner, PortDescriber {
  static final long MINUTE_MILLIS = 60_000;
  // 每个开放窗口持有累计值和槽占用两个 VALUE，受宿主每 Unit 的 256 值工作集上限约束。
  static final int MAX_OPEN_WINDOWS = 128;
  static final String WINDOW_STATE = "window-statistics";
  static final String TIMER_SLOTS = "timer-slots";
  static final String INPUT_KIND = "measurement";
  static final String OUTPUT_KIND = "temperature-window";
  static final ValueType MEASUREMENT = new ValueType.DecimalType(18, 2);
  static final ValueType SUM = new ValueType.DecimalType(24, 2);
  static final EventContract.KeySemantics DEVICE =
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));

  @Override
  public ValidationResult validateConfig(ConfigView config) {
    try {
      windowOrigin(config);
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      return invalidConfig("INVALID_WINDOW_ORIGIN", "/windowOriginMillis", "窗口原点须为整数毫秒。");
    }

    try {
      continuous(config);
    } catch (IllegalArgumentException invalid) {
      return invalidConfig("INVALID_INPUT_MODE", "/inputMode", "输入模式须为 BOUNDED 或 CONTINUOUS。");
    }
    return new ValidationResult(List.of());
  }

  private static ValidationResult invalidConfig(String code, String field, String message) {
    return new ValidationResult(List.of(new Diagnostic(code, Diagnostic.Severity.ERROR,
        Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, field, null), message, null, false, null)));
  }

  static boolean continuous(ConfigView config) {
    var mode = config.field("inputMode");
    // 缺省保持既有有限尾窗语义，也不向旧配置添加字段。
    if (!mode.present()) return false;
    if (mode.value() instanceof TextValue text) {
      if ("CONTINUOUS".equals(text.value())) return true;
      if ("BOUNDED".equals(text.value())) return false;
    }
    throw new IllegalArgumentException("PERIOD_INPUT_MODE_INVALID");
  }

  static long windowOrigin(ConfigView config) {
    var origin = config.field("windowOriginMillis");
    if (!origin.present()) return 0;
    // 公共配置将 JSON 数字规范化为精确十进制，和事件字段的 INT64 表达分别处理。
    if (!(origin.value() instanceof DecimalValue decimal)) throw new IllegalArgumentException("WINDOW_ORIGIN_NUMBER_REQUIRED");
    return decimal.value().longValueExact();
  }

  @Override
  public PortShape describePorts(ConfigView config) {
    var input = new PortContract.EventRequirement(Set.of(INPUT_KIND), Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME, List.of(new PortContract.FieldRequirement("value", MEASUREMENT, false, "Cel")),
        Set.of("GOOD", "BAD"), false, false);
    var output = new PortContract.EventRequirement(Set.of(OUTPUT_KIND), Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME, List.of(), Set.of("GOOD", "PARTIAL_TIME_RANGE"), false, false);
    return new PortShape(List.of(
        new PortContract("in", PortContract.Direction.INPUT, "temperature", new PortContract.Cardinality(1, 1),
            input, PortContract.OutputRule.NONE, null),
        new PortContract("out", PortContract.Direction.OUTPUT, "statistics", new PortContract.Cardinality(1, 1),
            output, PortContract.OutputRule.RESOLVED, null)));
  }

  @Override
  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    boolean continuous = continuous(config);
    var fields = Map.of(
        "count", field(ValueType.Primitive.INT64, null), "sum", field(SUM, "Cel"),
        "min", field(MEASUREMENT, "Cel"), "max", field(MEASUREMENT, "Cel"), "avg", field(MEASUREMENT, "Cel"),
        "windowId", field(ValueType.Primitive.STRING, null), "start", field(ValueType.Primitive.TIMESTAMP, null),
        "end", field(ValueType.Primitive.TIMESTAMP, null), "nominalEnd", field(ValueType.Primitive.TIMESTAMP, null));
    var event = new EventContract(new Identity(OUTPUT_KIND), Set.of(OUTPUT_KIND), fields, DEVICE,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
        Set.of("GOOD", "PARTIAL_TIME_RANGE"));
    var accumulator = new ValueType.ObjectType(Map.of(
        "count", new ValueType.FieldSpec(ValueType.Primitive.INT64, true),
        "sum", new ValueType.FieldSpec(SUM, true),
        "min", new ValueType.FieldSpec(MEASUREMENT, true),
        "max", new ValueType.FieldSpec(MEASUREMENT, true)));
    var state = new StateDescriptor(context.nodeId(), WINDOW_STATE, StateDescriptor.Kind.VALUE, DEVICE, accumulator,
        null, ValueType.Primitive.INT64, new Identity("public-value-json"), new Revision("1"),
        StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(512, 1));
    // 持续运行单独存放定时器槽占用。已发布窗口的统计 Schema 与有限计划保持一致。
    var stateDescriptors = continuous ? List.of(state, new StateDescriptor(context.nodeId(), TIMER_SLOTS,
        StateDescriptor.Kind.VALUE, DEVICE, ValueType.Primitive.INT64, null, ValueType.Primitive.INT64,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(64, 1))) : List.of(state);
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), DEVICE),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1,
            false, !continuous),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"), new Identity("default"));
    // 只有显式持续配置要求新宿主；包服务把 manifest 中的通用部署能力合入最终节点准入证据。
    var capabilities = continuous ? Set.of("PORT_DISCOVERY_V1", ManifestCapabilityRegistry.CONTINUOUS_POINT_INPUT_V1)
        : Set.of("PORT_DISCOVERY_V1");
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), Map.of("out", event), stateDescriptors, requirements, Map.of(), capabilities, List.of());
  }

  private static EventContract.Field field(ValueType type, String unit) {
    return new EventContract.Field(type, true, unit, null);
  }
}
