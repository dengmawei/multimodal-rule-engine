package io.gewu.examples.metershift;

import io.gewu.platform.contracts.Diagnostic;
import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PortContract;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;

/** 公共环节以冻结协议连接，业务算子只声明端口、状态及日历依赖。 */
abstract class MeterPlanner implements OperatorPlanner, PortDescriber {
  static final String PROFILE_CAPABILITY = "INTERVAL_COVERAGE_TIME_V1";
  static final Identity PROFILE = new Identity("interval-coverage-event-time-ms-v1");
  static final Set<String> STATE_CAPABILITIES =
      Set.of("KEYED_STATE_V1", "NAMESPACED_VALUE_STATE_V1", "WATERMARK_AWARE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL");
  private final EventContract input;
  private final Map<String, EventContract> outputs;
  private final Set<String> fields;
  private final Set<String> capabilities;

  MeterPlanner(EventContract input, Map<String, EventContract> outputs, Set<String> fields, Set<String> capabilities) {
    this.input = input;
    this.outputs = outputs;
    this.fields = fields;
    var declared = new HashSet<>(capabilities);
    declared.addAll(Set.of(PROFILE_CAPABILITY, "PORT_DISCOVERY_V1"));
    this.capabilities = Set.copyOf(declared);
  }

  @Override public final ValidationResult validateConfig(ConfigView config) {
    if (!fields.equals(config.value().values().keySet())) {
      return new ValidationResult(List.of(error("", "必填配置缺失或包含未声明的字段。")));
    }
    try {
      validate(new MeterConfiguration(config));
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | IllegalStateException | ArithmeticException invalid) {
      return new ValidationResult(List.of(error("", "检查标识、班次范围及表计参数的类型和取值。")));
    }
  }

  @Override public final PortShape describePorts(ConfigView config) {
    var ports = new ArrayList<PortContract>();
    if (input != null) {
      ports.add(new PortContract("in", PortContract.Direction.INPUT, "input",
          new PortContract.Cardinality(1, 1), requirement(input), PortContract.OutputRule.NONE, null));
    }
    outputs.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
      boolean audit = "error".equals(entry.getKey());
      ports.add(new PortContract(entry.getKey(), PortContract.Direction.OUTPUT, audit ? "audit" : "output",
          new PortContract.Cardinality(audit ? 0 : 1, 1), requirement(entry.getValue()),
          PortContract.OutputRule.RESOLVED, null));
    });
    return new PortShape(ports);
  }

  @Override public final ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    validate(new MeterConfiguration(config));
    if (input != null && IntervalCoverageContract.matches(input)) {
      var bound = inputs.byPort().getOrDefault("in", List.of());
      if (bound.size() != 1 || !IntervalCoverageContract.matches(bound.get(0).contract())) {
        throw new IllegalArgumentException("INTERVAL_COVERAGE_INPUT_CONTRACT_REQUIRED");
      }
    }

    var binding = context.binding();
    var demands = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), MeterContracts.DEVICE),
        new NodeRequirements.Time(EVENT_TIME, PROFILE, false, capabilities.contains("BOUNDED_FINALIZE_BEFORE_TERMINAL")),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND), new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), outputs, states(context.nodeId()), demands,
        dependencies(new MeterConfiguration(config), context.resources()), capabilities, List.of());
  }

  void validate(MeterConfiguration settings) {}

  List<StateDescriptor> states(Identity nodeId) { return List.of(); }

  Map<Identity, PackageDigest> dependencies(MeterConfiguration settings, Map<Identity, ResourceSnapshot> resources) {
    if (!fields.contains("calendarId")) return Map.of();
    var calendar = settings.calendar(resources).snapshot();
    return Map.of(calendar.resourceId(), calendar.contentDigest());
  }

  static StateDescriptor managed(Identity nodeId, String name, ValueType type, ValueType namespace, long bytes) {
    return new StateDescriptor(nodeId, name, StateDescriptor.Kind.VALUE, MeterContracts.DEVICE, type, null, namespace,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(bytes, 1));
  }

  static Set<String> union(Set<String> first, Set<String> second) {
    var both = new HashSet<>(first);
    both.addAll(second);
    return Set.copyOf(both);
  }

  private static PortContract.EventRequirement requirement(EventContract contract) {
    var fields = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var field = entry.getValue();
      if (field.type() instanceof ValueType.NullableType nullable) {
        return new PortContract.FieldRequirement(entry.getKey(), nullable.type(), true, field.unit());
      }
      return new PortContract.FieldRequirement(entry.getKey(), field.type(), false, field.unit());
    }).toList();
    return new PortContract.EventRequirement(contract.recordKinds(), Set.of(APPEND), EVENT_TIME, fields,
        contract.qualityCodes(), false);
  }

  private static Diagnostic error(String pointer, String message) {
    return new Diagnostic("METER_CONFIG_INVALID", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(null, pointer, null), message, null, false, null);
  }
}
