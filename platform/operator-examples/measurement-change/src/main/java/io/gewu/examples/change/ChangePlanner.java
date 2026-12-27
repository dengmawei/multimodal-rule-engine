package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 固定同一字段、单位和单向追加语义。周期累计值及其各版快照均不能进入相邻差值。 */
abstract class ChangePlanner implements OperatorPlanner, PortDescriber {
  static final int PENDING_LIMIT = 32;
  private static final ManagedProfile PROFILE = new ManagedProfile(
      ManagedProfile.Entry.EVENT, ManagedProfile.Clocks.EVENT_TIME,
      Set.of(ManagedProfile.Storage.VALUE, ManagedProfile.Storage.MAP));
  private final boolean counter;
  private final Set<String> parameters;

  ChangePlanner(boolean counter, String... extra) {
    this.counter = counter;
    var fields = new HashSet<>(Set.of("field", "unit", "maxGapMillis"));
    fields.addAll(List.of(extra));
    parameters = Set.copyOf(fields);
  }

  abstract EventContract outputContract(ObjectValue config);
  abstract void validate(ObjectValue config);

  Map<Identity, PackageDigest> dependencies(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    return Map.of();
  }

  static long gap(ObjectValue config) {
    var value = config.values().get("maxGapMillis");
    if (value instanceof DecimalValue d) return d.value().longValueExact();
    if (value instanceof Int64Value n) return n.value();
    if (value instanceof Int32Value n) return n.value();
    throw new IllegalArgumentException("INVALID_GAP");
  }

  private void check(ObjectValue config) {
    if (!parameters.equals(config.values().keySet()) || gap(config) <= 0 || gap(config) > 86_400_000)
      throw new IllegalArgumentException("INVALID_FIELDS_OR_GAP");
    new Identity(string(config, "field"));
    if (string(config, "unit").length() > 32) throw new IllegalArgumentException("INVALID_UNIT");
    validate(config);
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      check(config.value());
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      return new ValidationResult(List.of(new Diagnostic("CHANGE_CONFIG_INVALID", Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
          "检查目标字段、单位、最大可比间隔及计量依据。", null, false, null)));
    }
  }

  private static PortContract port(boolean input, EventContract contract) {
    var fields = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var type = entry.getValue().type();
      return new PortContract.FieldRequirement(entry.getKey(),
          type instanceof ValueType.NullableType optional ? optional.type() : type,
          type instanceof ValueType.NullableType, entry.getValue().unit());
    }).toList();
    return new PortContract(input ? "in" : "out",
        input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT,
        input ? "input" : "output", new PortContract.Cardinality(1, input ? 1 : 16),
        new PortContract.EventRequirement(contract.recordKinds(), Set.of(APPEND), EVENT_TIME,
            fields, contract.qualityCodes(), false),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  @Override public PortShape describePorts(ConfigView config) {
    return new PortShape(List.of(port(true, input(counter, string(config.value(), "unit"))),
        port(false, outputContract(config.value()))));
  }

  private StateDescriptor state(Identity node, boolean map) {
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    input(counter, "unit").fields().forEach((key, value) ->
        fields.put(key, new ValueType.FieldSpec(value.type(), true)));
    fields.put("at", new ValueType.FieldSpec(INT64, true));
    fields.put("status", new ValueType.FieldSpec(STRING, true));
    return new StateDescriptor(node, map ? "pending" : "lastExplained",
        map ? StateDescriptor.Kind.MAP : StateDescriptor.Kind.VALUE, KEY,
        new ValueType.ObjectType(fields), map ? STRING : null, null,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(map ? 14_336 : 2_048, map ? PENDING_LIMIT : 1));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    check(config.value());
    var edges = inputs.byPort().getOrDefault("in", List.of());
    if (inputs.byPort().size() != 1 || edges.size() != 1
        || !input(counter, string(config.value(), "unit")).equals(edges.get(0).contract()))
      throw new IllegalArgumentException("ADJACENT_MEASUREMENTS_REQUIRED");

    var binding = context.binding();
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), KEY),
        new NodeRequirements.Time(EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND),
        new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(),
        config, binding.configFingerprint(), describePorts(config), Map.of("out", outputContract(config.value())),
        List.of(state(context.nodeId(), false), state(context.nodeId(), true)), requirements,
        dependencies(config.value(), context.resources()),
        Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", PROFILE.capability()), List.of());
  }
}
