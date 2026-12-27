package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.IntervalCoverageContract.QUANTITY_TYPE;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 独立的受管区间报告。旧有界包保留原来的入口、时钟与状态格式。 */
public final class ReportPlanner implements OperatorPlanner, PortDescriber {
  static final String FINAL = "periodFinal";
  static final String EVIDENCE = "intervalEvidence";
  static final String CURSOR = "settlementPosition";
  static final String OPEN = "openPeriods";
  private static final EventContract INPUT = IntervalCoverageContract.contract();
  private static final ManagedProfile PROFILE = new ManagedProfile(ManagedProfile.Entry.EVENT,
      ManagedProfile.Clocks.RUNTIME_CLOCK, Set.of(ManagedProfile.Storage.VALUE, ManagedProfile.Storage.MAP));
  private static final ValueType OPTIONAL = new ValueType.NullableType(QUANTITY_TYPE);
  private static final ValueType GAPS = new ValueType.ArrayType(structure(Map.of(
      "start", INT64, "end", INT64, "reason", STRING, "intervalId", new ValueType.NullableType(STRING))));
  private static final ValueType POSITION = structure(Map.of("next", INT64, "explained", INT64, "closed", INT64,
      "receipts", new ValueType.ArrayType(STRING)));
  private static final ValueType TOTALS = structure(Map.of("quantity", QUANTITY_TYPE, "covered", INT64, "gaps", GAPS));

  private static ValueType structure(Map<String, ValueType> types) {
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    types.forEach((key, type) -> fields.put(key, new ValueType.FieldSpec(type, true)));
    return new ValueType.ObjectType(fields);
  }

  private static Map<String, EventContract.Field> fields(Map<String, ValueType> types) {
    var fields = new TreeMap<String, EventContract.Field>();
    types.forEach((key, type) -> fields.put(key, new EventContract.Field(type, true, null, null)));
    return fields;
  }

  static final EventContract OUTPUT = new EventContract(new Identity("interval-report-v1"), Set.of(FINAL, EVIDENCE),
      fields(Map.of("coverageDomain", STRING, "unit", STRING, "calendarId", STRING, "calendarVersion", STRING,
          "view", STRING, "zoneId", STRING, "start", INT64, "end", INT64, "resultId", STRING, "revision", INT64)),
      INPUT.keySemantics(), new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, Map.of()),
      INPUT.changeSemantics(), Set.of("GOOD", "PARTIAL", "UNAVAILABLE", "UNKNOWN"),
      Map.of(FINAL, fields(Map.of("periodId", STRING, "periodKind", STRING, "date", STRING, "cutoff", INT64,
              "knownQuantity", OPTIONAL, "totalQuantity", OPTIONAL, "coveredMillis", INT64, "expectedMillis", INT64,
              "gaps", GAPS, "completeness", STRING)),
          EVIDENCE, fields(Map.of("intervalId", STRING, "category", STRING, "quantity", OPTIONAL, "reason", STRING,
              "periodIds", new ValueType.ArrayType(STRING)))));

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      ReportCalendar.validate(config.value());
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      return new ValidationResult(List.of(new Diagnostic("REPORT_CONFIG_INVALID", Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
          "检查计量范围、单向用量、发布日历与按已收截止策略。", null, false, null)));
    }
  }

  private static PortContract port(boolean input, EventContract contract) {
    var requirements = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey())
        .map(e -> new PortContract.FieldRequirement(e.getKey(), e.getValue().type(), false, null)).toList();
    return new PortContract(input ? "in" : "out",
        input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT,
        input ? "input" : "output", new PortContract.Cardinality(1, input ? 1 : 16),
        new PortContract.EventRequirement(contract.recordKinds(), Set.of(APPEND), EVENT_TIME,
            requirements, contract.qualityCodes(), false),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  @Override public PortShape describePorts(ConfigView config) {
    return new PortShape(List.of(port(true, INPUT), port(false, OUTPUT)));
  }

  private static StateDescriptor state(Identity node, boolean periods) {
    return new StateDescriptor(node, periods ? OPEN : CURSOR,
        periods ? StateDescriptor.Kind.MAP : StateDescriptor.Kind.VALUE, INPUT.keySemantics(),
        periods ? TOTALS : POSITION, periods ? STRING : null, null, new Identity("public-value-json"),
        new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(periods ? 12_288 : 4_096, periods ? 16 : 1));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var edges = inputs.byPort().getOrDefault("in", List.of());
    if (inputs.byPort().size() != 1 || edges.size() != 1 || !INPUT.equals(edges.get(0).contract()))
      throw new IllegalArgumentException("REPORT_QUANTITY_INTERVAL_REQUIRED");

    var calendar = ReportCalendar.bind(config.value(), context.resources());
    var binding = context.binding();
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), INPUT.keySemantics()),
        new NodeRequirements.Time(EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND),
        new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(),
        config, binding.configFingerprint(), describePorts(config), Map.of("out", OUTPUT),
        List.of(state(context.nodeId(), false), state(context.nodeId(), true)), requirements, calendar.dependencies(),
        Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", PROFILE.capability()), List.of());
  }
}
