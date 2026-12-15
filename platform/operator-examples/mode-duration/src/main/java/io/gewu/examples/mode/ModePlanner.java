package io.gewu.examples.mode;

import static io.gewu.platform.contracts.EventContract.ChangeMode.UPSERT;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 冻结每个工况阶段的完整变化、状态格式与固定日历依赖。 */
abstract class ModePlanner implements OperatorPlanner, PortDescriber {
  static final Identity PROFILE = NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1;
  static final String CAPABILITY = ManifestCapabilityRegistry.MODE_COVERAGE_TIME_V1;
  private final EventContract input;
  private final EventContract output;
  private final Set<String> fields;
  private final boolean timer;

  ModePlanner(EventContract input, EventContract output, Set<String> fields, boolean timer) {
    this.input = input;
    this.output = output;
    this.fields = fields;
    this.timer = timer;
  }

  @Override public final ValidationResult validateConfig(ConfigView config) {
    try {
      if (!fields.equals(config.value().values().keySet())) throw new IllegalArgumentException("MODE_FIELDS_INVALID");
      var settings = new ModeSettings(config);
      if (fields.contains("calendarId")) {
        settings.range();
        settings.identity("calendarId");
        settings.identity("coverageDomain");
      }
      if (fields.contains("validityMillis")) settings.validity();
      if (fields.contains("deviceId")) settings.identity("deviceId");
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      return new ValidationResult(List.of(new Diagnostic("MODE_CONFIG_INVALID", Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
          "检查工况配置字段、分析范围及有效期限。", null, false, null)));
    }
  }

  @Override public final PortShape describePorts(ConfigView config) {
    var ports = new ArrayList<PortContract>();
    if (input != null) ports.add(port("in", PortContract.Direction.INPUT, input, PortContract.OutputRule.NONE));
    if (output != null) ports.add(port("out", PortContract.Direction.OUTPUT, output, PortContract.OutputRule.RESOLVED));
    return new PortShape(ports);
  }

  @Override public final ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    if (!validateConfig(config).diagnostics().isEmpty()) throw new IllegalArgumentException("MODE_CONFIG_INVALID");
    var bound = inputs.byPort().getOrDefault("in", List.of());
    if ((input == null && !inputs.byPort().isEmpty()) || (input != null &&
        (inputs.byPort().size() != 1 || bound.size() != 1 || !input.equals(bound.get(0).contract())))) {
      throw new IllegalArgumentException("MODE_INPUT_CONTRACT_MISMATCH");
    }

    var states = states(context.nodeId());
    boolean stateful = !states.isEmpty();
    var capabilities = new HashSet<>(Set.of(CAPABILITY, "PORT_DISCOVERY_V1"));
    if (stateful) capabilities.addAll(Set.of("KEYED_STATE_V1", "WATERMARK_AWARE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL"));
    if (states.stream().anyMatch(state -> state.namespaceSchema() != null)) capabilities.add("NAMESPACED_VALUE_STATE_V1");
    if (timer) capabilities.add("EVENT_TIME_TIMER_V1");
    if (IntervalCoverageContract.matchesMode(input) || IntervalCoverageContract.matchesMode(output)) {
      capabilities.add("BUSINESS_COVERAGE_V1");
    }
    var resource = fields.contains("calendarId") ? new ModeSettings(config).calendar(context.resources()) : null;
    var dependencies = resource == null ? Map.<Identity, PackageDigest>of()
        : Map.of(resource.resourceId(), resource.contentDigest());
    var demands = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), ModeContracts.DEVICE),
        new NodeRequirements.Time(EVENT_TIME, PROFILE,
            input != null && input.changeSemantics().modes().contains(UPSERT), stateful),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE,
        output == null ? Set.of() : output.changeSemantics().modes(), new Identity("append"), new Identity("default"));
    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), output == null ? Map.of() : Map.of("out", output), states, demands, dependencies, capabilities,
        List.of());
  }

  List<StateDescriptor> states(Identity nodeId) { return List.of(); }

  static StateDescriptor state(Identity node, String name, ValueType value, ValueType namespace, long bytes) {
    return new StateDescriptor(node, name, StateDescriptor.Kind.VALUE, ModeContracts.DEVICE, value, null, namespace,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(bytes, 1));
  }

  private static PortContract port(String name, PortContract.Direction direction, EventContract contract,
      PortContract.OutputRule rule) {
    var fields = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var field = entry.getValue();
      return field.type() instanceof ValueType.NullableType nullable
          ? new PortContract.FieldRequirement(entry.getKey(), nullable.type(), true, field.unit())
          : new PortContract.FieldRequirement(entry.getKey(), field.type(), false, field.unit());
    }).toList();
    return new PortContract(name, direction, name, new PortContract.Cardinality(1, 1),
        new PortContract.EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(), EVENT_TIME,
            fields, contract.qualityCodes(), false), rule, null);
  }
}
