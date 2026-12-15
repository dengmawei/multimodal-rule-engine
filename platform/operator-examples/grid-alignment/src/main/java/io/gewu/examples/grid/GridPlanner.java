package io.gewu.examples.grid;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;

/** 冻结单个阶段的事件形状、键域、固定资源及必要能力。 */
abstract class GridPlanner implements OperatorPlanner, PortDescriber {
  static final Identity PROFILE = NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1;
  static final String CAPABILITY = ManifestCapabilityRegistry.GRID_ALIGNMENT_TIME_V1;
  private final EventContract input;
  private final EventContract output;
  private final EventContract.KeySemantics key;
  private final boolean usesGrid;
  private final boolean finalizes;
  private final Map<String, Consumer<ConfigView>> extra;

  GridPlanner(EventContract input, EventContract output, EventContract.KeySemantics key,
      boolean usesGrid, boolean finalizes, Map<String, Consumer<ConfigView>> extra) {
    this.input = input;
    this.output = output;
    this.key = key;
    this.usesGrid = usesGrid;
    this.finalizes = finalizes;
    this.extra = extra;
  }

  @Override public final ValidationResult validateConfig(ConfigView config) {
    var diagnostics = new ArrayList<Diagnostic>();
    var known = new HashSet<>(extra.keySet());
    if (usesGrid) {
      known.addAll(GridDefinition.FIELDS);
      known.add("relationId");
      validate(diagnostics, "gridId", () -> GridDefinition.read(config));
      validate(diagnostics, "relationId", () -> GridDefinition.text(config, "relationId"));
    }
    var unexpected = new TreeSet<>(config.value().values().keySet());
    unexpected.removeAll(known);
    unexpected.forEach(name -> diagnostics.add(diagnostic(name, "此算子未声明该配置项。")));
    extra.keySet().stream().sorted().forEach(name ->
        validate(diagnostics, name, () -> extra.get(name).accept(config)));
    return new ValidationResult(diagnostics);
  }

  @Override public final PortShape describePorts(ConfigView config) {
    var ports = new ArrayList<PortContract>();
    if (input != null) ports.add(new PortContract("in", PortContract.Direction.INPUT, "input",
        new PortContract.Cardinality(1, 1), demand(input), PortContract.OutputRule.NONE, null));
    if (output != null) ports.add(new PortContract("out", PortContract.Direction.OUTPUT, "output",
        new PortContract.Cardinality(1, 1), demand(output), PortContract.OutputRule.RESOLVED, null));
    return new PortShape(ports);
  }

  @Override public final ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var validated = validateConfig(config);
    if (!validated.diagnostics().isEmpty()) throw new IllegalArgumentException("GRID_CONFIGURATION_INVALID");
    var upstream = inputs.byPort().getOrDefault("in", List.of());
    if ((input == null && !inputs.byPort().isEmpty()) || (input != null &&
        (inputs.byPort().size() != 1 || upstream.size() != 1 || !input.equals(upstream.get(0).contract())))) {
      throw new IllegalArgumentException("GRID_INPUT_CONTRACT_MISMATCH");
    }

    var binding = context.binding();
    var states = states(context);
    var capabilities = new HashSet<>(Set.of("PORT_DISCOVERY_V1", CAPABILITY));
    if (!states.isEmpty()) capabilities.add("KEYED_STATE_V1");
    if (states.stream().anyMatch(state -> state.namespaceSchema() != null)) capabilities.add("NAMESPACED_VALUE_STATE_V1");
    if (finalizes) capabilities.addAll(Set.of("BOUNDED_FINALIZE_BEFORE_TERMINAL", "WATERMARK_AWARE_V1"));
    var partition = new NodeRequirements.Partition(new Identity(key.equals(GridRecords.DEVICE) ? "devices" : "groups"), key);
    var requirements = new NodeRequirements(partition, new NodeRequirements.Time(EVENT_TIME, PROFILE, false, finalizes),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND), new Identity("append"), new Identity("default"));
    var dependencies = usesGrid ? GridMembership.read(config, context.resources()).dependencies()
        : Map.<Identity, PackageDigest>of();

    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), output == null ? Map.of() : Map.of("out", output), states, requirements, dependencies,
        capabilities, List.of());
  }

  List<StateDescriptor> states(ResolveContext context) { return List.of(); }

  private static PortContract.EventRequirement demand(EventContract contract) {
    var fields = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var field = entry.getValue();
      return field.type() instanceof ValueType.NullableType nullable
          ? new PortContract.FieldRequirement(entry.getKey(), nullable.type(), true, field.unit())
          : new PortContract.FieldRequirement(entry.getKey(), field.type(), false, field.unit());
    }).toList();
    return new PortContract.EventRequirement(contract.recordKinds(), Set.of(APPEND), EVENT_TIME, fields,
        contract.qualityCodes(), false);
  }

  private static void validate(List<Diagnostic> diagnostics, String field, Runnable check) {
    try {
      check.run();
    } catch (IllegalArgumentException | ArithmeticException failure) {
      diagnostics.add(diagnostic(field, "配置缺少有效值，或超出当前网格能力边界。"));
    }
  }

  private static Diagnostic diagnostic(String field, String message) {
    String pointer = "/" + field.replace("~", "~0").replace("/", "~1");
    return new Diagnostic("GRID_CONFIGURATION_INVALID", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(null, pointer, null), message, null, false, null);
  }
}
