package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.Diagnostic;
import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.ManifestCapabilityRegistry;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PortContract;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.InputContracts;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.OperatorPlanner;
import io.gewu.platform.sdk.PortDescriber;
import io.gewu.platform.sdk.PortShape;
import io.gewu.platform.sdk.ResolveContext;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.StateDescriptor;
import io.gewu.platform.sdk.ValidationResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.ChangeMode.UPSERT;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;

/** 冻结每个独立业务算子的端口、键域、状态量及配置来源。 */
abstract class TemperaturePlanner implements OperatorPlanner, PortDescriber {
  private final EventContract input;
  private final Map<String, EventContract> outputs;
  private final EventContract.KeySemantics key;
  private final boolean fixedRelation;
  private final Map<String, Consumer<ConfigView>> settings;

  TemperaturePlanner(EventContract input, Map<String, EventContract> outputs, EventContract.KeySemantics key,
      boolean fixedRelation, Map<String, Consumer<ConfigView>> settings) {
    this.input = input;
    this.outputs = outputs;
    this.key = key;
    this.fixedRelation = fixedRelation;
    this.settings = settings;
  }

  @Override
  public final ValidationResult validateConfig(ConfigView config) {
    var diagnostics = new ArrayList<Diagnostic>();
    config.value().values().keySet().stream().sorted().filter(name -> !settings.containsKey(name))
        .forEach(name -> diagnostics.add(TemperatureConfig.error(name, "此算子没有该配置项。")));
    settings.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(setting -> {
      try {
        setting.getValue().accept(config);
      } catch (IllegalArgumentException | ArithmeticException failure) {
        diagnostics.add(TemperatureConfig.error(setting.getKey(), "配置值超出该算子声明的类型或范围。"));
      }
    });
    return new ValidationResult(diagnostics);
  }

  @Override
  public final PortShape describePorts(ConfigView config) {
    var ports = new ArrayList<PortContract>();
    if (input != null) {
      ports.add(new PortContract("in", PortContract.Direction.INPUT, "input",
          new PortContract.Cardinality(1, 1), require(input), PortContract.OutputRule.NONE, null));
    }
    outputs.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(output -> {
      boolean error = output.getValue().equals(TemperatureContracts.ERROR);
      ports.add(new PortContract(output.getKey(), PortContract.Direction.OUTPUT, error ? "audit" : "output",
          new PortContract.Cardinality(error ? 0 : 1, 1), require(output.getValue()), PortContract.OutputRule.RESOLVED, null));
    });
    return new PortShape(ports);
  }

  @Override
  public final ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    Map<Identity, PackageDigest> dependencies =
        fixedRelation ? FixedRelation.bound(config, context.resources()).dependencies() : Map.of();
    boolean consumesUpdates = input != null && input.changeSemantics().modes().contains(UPSERT);
    var modes = outputs.values().stream().flatMap(output -> output.changeSemantics().modes().stream())
        .collect(Collectors.toUnmodifiableSet());
    var requirements = new NodeRequirements(
        new NodeRequirements.Partition(new Identity(key.equals(TemperatureContracts.DEVICE) ? "devices" : "groups"), key),
        new NodeRequirements.Time(EVENT_TIME, NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1, consumesUpdates, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, modes.isEmpty() ? Set.of(APPEND) : modes,
        new Identity(modes.contains(UPSERT) ? "complete-upsert" : "append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), outputs, states(context), requirements, dependencies,
        Set.of("PORT_DISCOVERY_V1", ManifestCapabilityRegistry.STAGE_EXCHANGE_TIME_V1), List.of());
  }

  List<StateDescriptor> states(ResolveContext context) {
    return List.of();
  }

  private static PortContract.EventRequirement require(EventContract contract) {
    var fields = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var field = entry.getValue();
      if (field.type() instanceof ValueType.NullableType nullable) {
        return new PortContract.FieldRequirement(entry.getKey(), nullable.type(), true, field.unit());
      }
      return new PortContract.FieldRequirement(entry.getKey(), field.type(), false, field.unit());
    }).toList();
    return new PortContract.EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(), EVENT_TIME, fields,
        contract.qualityCodes(), contract.changeSemantics().modes().contains(UPSERT));
  }
}
